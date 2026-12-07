#include "lauxlib.h"
#include "lua.h"
#include "lualib.h"
#include "json/yyjson.h"
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define PLUGIN_LIMIT (4u * 1024u * 1024u)
#define TOTAL_LIMIT (24u * 1024u * 1024u)
#define MAX_INSTRUCTIONS 5000000u
#define MAX_TASKS 64
#define CO_POOL_MAX 4
#define CPU_NS 50000000ull
#define WALL_NS 200000000ull
/* CPU spent inside trusted host calls is credited back to the script, up to this much per slice.
   The 200ms wall budget is not extended, so a script cannot loop on host calls to starve others. */
#define HOST_CREDIT_NS 100000000ull
#define JSON_LIMIT (1024u * 1024u)

enum { DONE, WAITING, SCRIPT_ERROR, CPU_ERROR, MEMORY_ERROR, WALL_ERROR, YIELD_ERROR };
typedef struct {
    lua_State *co;
    int ref, id, waiting;
} Task;
typedef struct {
    lua_State *co;
    int ref;
} PooledCo;
typedef struct {
    lua_State *L;
    size_t used;
    uint64_t deadline, wall_deadline, host_credit;
    uint64_t host_cpu, host_max_cpu, compile_cpu;
    unsigned host_calls;
    char host_max_method[64];
    unsigned instructions, clock_ticks, pattern_steps;
    int exhausted, memory_limit, next_task, dispatch_ref, timer_ref;
    Task tasks[MAX_TASKS], *running;
    PooledCo co_pool[CO_POOL_MAX];
    int co_pool_count;
    JNIEnv *env;
    jobject host;
    jmethodID call;
} Runtime;
static size_t total_used;
static char json_null_key, json_array_key;
static uint64_t nanos(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}
static uint64_t cpu_nanos(void) {
    struct timespec t;
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t);
    return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}
static void *limited_alloc(void *ud, void *p, size_t old, size_t next) {
    Runtime *r = ud;
    if (!p)
        old = 0;
    if (!next) {
        free(p);
        r->used -= old;
        total_used -= old;
        return NULL;
    }
    if (next > old && (next - old > PLUGIN_LIMIT - r->used || next - old > TOTAL_LIMIT - total_used)) {
        r->memory_limit = 1;
        return NULL;
    }
    void *result = realloc(p, next);
    if (result) {
        r->used = r->used - old + next;
        total_used = total_used - old + next;
    }
    return result;
}
static Runtime *owner(lua_State *L) { return *(Runtime **)lua_getextraspace(L); }
static int check_budget_at(lua_State *L, int check_time, uint64_t now_cpu, uint64_t now_wall) {
    Runtime *r = owner(L);
    if (!r->exhausted) {
        if (r->memory_limit)
            r->exhausted = MEMORY_ERROR;
        else if (r->instructions >= MAX_INSTRUCTIONS)
            r->exhausted = CPU_ERROR;
        else if (check_time && now_cpu >= r->deadline)
            r->exhausted = CPU_ERROR;
        else if (check_time && now_wall >= r->wall_deadline)
            r->exhausted = WALL_ERROR;
    }
    if (r->exhausted)
        return luaL_error(L, r->exhausted == WALL_ERROR     ? "plugin wall budget exceeded"
                             : r->exhausted == MEMORY_ERROR ? "plugin memory budget exceeded"
                                                            : "plugin CPU budget exceeded");
    return 0;
}
static int check_budget(lua_State *L, int read_clock) {
    if (read_clock)
        return check_budget_at(L, 1, cpu_nanos(), nanos());
    return check_budget_at(L, 0, 0, 0);
}
static void budget(lua_State *L, lua_Debug *ar) {
    Runtime *r = owner(L);
    r->instructions += 1000;
    // Instruction limit is checked each hook; syscall clocks only every 10k instructions.
    check_budget(L, ++r->clock_ticks % 10 == 0);
}
void tos_pattern_step(lua_State *L) {
    Runtime *r = owner(L);
    if (++r->pattern_steps % 256 == 0) {
        r->instructions += 256;
        check_budget(L, 1);
    }
}
static void begin_slice_at(Runtime *r, uint64_t cpu, uint64_t wall) {
    r->instructions = r->clock_ticks = r->pattern_steps = 0;
    r->exhausted = r->memory_limit = 0;
    r->deadline = cpu + CPU_NS;
    r->wall_deadline = wall + WALL_NS;
    r->host_credit = 0;
    r->host_cpu = r->host_max_cpu = r->compile_cpu = 0;
    r->host_calls = 0;
    r->host_max_method[0] = '\0';
}
static void begin_slice(Runtime *r) {
    begin_slice_at(r, cpu_nanos(), nanos());
}
static int finish_safe_call(lua_State *L, int status, lua_KContext extra) {
    check_budget(L, 1);
    if (status != LUA_OK && status != LUA_YIELD) {
        lua_pushboolean(L, 0);
        lua_pushvalue(L, -2);
        return 2;
    }
    return lua_gettop(L) - (int)extra;
}
static int safe_pcall(lua_State *L) {
    check_budget(L, 0);
    luaL_checkany(L, 1);
    lua_pushboolean(L, 1);
    lua_insert(L, 1);
    int status = lua_pcallk(L, lua_gettop(L) - 2, LUA_MULTRET, 0, 0, finish_safe_call);
    return finish_safe_call(L, status, 0);
}
static int safe_xpcall(lua_State *L) {
    check_budget(L, 0);
    int n = lua_gettop(L);
    luaL_checktype(L, 2, LUA_TFUNCTION);
    lua_pushboolean(L, 1);
    lua_pushvalue(L, 1);
    lua_rotate(L, 3, 2);
    int status = lua_pcallk(L, n - 2, LUA_MULTRET, 2, 2, finish_safe_call);
    return finish_safe_call(L, status, 2);
}
/* JNI's NewStringUTF is modified UTF-8. Lua and plugin files use real UTF-8. */
static size_t utf16_to_utf8(const jchar *u, jsize len, char *out) {
    size_t n = 0;
    for (jsize i = 0; i < len; i++) {
        uint32_t c = u[i];
        if (c < 0x80) {
            out[n++] = (char)c;
            continue;
        }
        if (c >= 0xd800 && c <= 0xdbff && i + 1 < len && u[i + 1] >= 0xdc00 && u[i + 1] <= 0xdfff)
            c = 0x10000 + ((c - 0xd800) << 10) + (u[++i] - 0xdc00);
        else if (c >= 0xd800 && c <= 0xdfff)
            c = 0xfffd;
        if (c < 0x800) {
            out[n++] = (char)(0xc0 | (c >> 6));
            out[n++] = (char)(0x80 | (c & 63));
        } else if (c < 0x10000) {
            out[n++] = (char)(0xe0 | (c >> 12));
            out[n++] = (char)(0x80 | ((c >> 6) & 63));
            out[n++] = (char)(0x80 | (c & 63));
        } else {
            out[n++] = (char)(0xf0 | (c >> 18));
            out[n++] = (char)(0x80 | ((c >> 12) & 63));
            out[n++] = (char)(0x80 | ((c >> 6) & 63));
            out[n++] = (char)(0x80 | (c & 63));
        }
    }
    return n;
}
static char *java_utf8_n(JNIEnv *env, jstring value, size_t *bytes) {
    jsize len = (*env)->GetStringLength(env, value);
    const jchar *u = (*env)->GetStringChars(env, value, NULL);
    char *out = malloc((size_t)len * 3 + 1);
    if (!out) {
        (*env)->ReleaseStringChars(env, value, u);
        return NULL;
    }
    size_t n = utf16_to_utf8(u, len, out);
    if (bytes)
        *bytes = n;
    out[n] = 0;
    (*env)->ReleaseStringChars(env, value, u);
    return out;
}
static char *java_utf8_short(JNIEnv *env, jstring value, char *stack_buf, size_t stack_cap, size_t *bytes) {
    jsize len = (*env)->GetStringLength(env, value);
    if (len <= 128 && (size_t)len * 3 + 1 <= stack_cap) {
        jchar u[128];
        if (len > 0)
            (*env)->GetStringRegion(env, value, 0, len, u);
        size_t n = utf16_to_utf8(u, len, stack_buf);
        stack_buf[n] = 0;
        if (bytes)
            *bytes = n;
        return stack_buf;
    }
    return java_utf8_n(env, value, bytes);
}
static jstring utf8_java_n(JNIEnv *env, const char *s, size_t len) {
    if (len == 0) {
        jchar empty = 0;
        return (*env)->NewString(env, &empty, 0);
    }
    jchar stack_buf[512];
    jchar *out = len <= 512 ? stack_buf : malloc((len + 1) * sizeof(jchar));
    if (!out)
        return (*env)->NewStringUTF(env, "native allocation failed");
    size_t n = 0;
    for (size_t i = 0; i < len;) {
        uint32_t c = (unsigned char)s[i++];
        if (c < 0x80) {
            out[n++] = (jchar)c;
            continue;
        }
        int extra = 0;
        uint32_t minimum = 0;
        if (c >= 0xf0 && c <= 0xf4) {
            c &= 7;
            extra = 3;
            minimum = 0x10000;
        } else if (c >= 0xe0 && c <= 0xef) {
            c &= 15;
            extra = 2;
            minimum = 0x800;
        } else if (c >= 0xc2 && c <= 0xdf) {
            c &= 31;
            extra = 1;
            minimum = 0x80;
        } else
            c = 0xfffd;
        int valid = 1;
        for (int j = 0; j < extra; j++) {
            if (i >= len || ((unsigned char)s[i] & 0xc0) != 0x80) {
                valid = 0;
                break;
            }
            c = (c << 6) | ((unsigned char)s[i++] & 63);
        }
        if (!valid || c < minimum || c > 0x10ffff || (c >= 0xd800 && c <= 0xdfff))
            c = 0xfffd;
        if (c >= 0x10000) {
            c -= 0x10000;
            out[n++] = (jchar)(0xd800 + (c >> 10));
            out[n++] = (jchar)(0xdc00 + (c & 1023));
        } else
            out[n++] = (jchar)c;
    }
    jstring result = (*env)->NewString(env, out, (jsize)n);
    if (out != stack_buf)
        free(out);
    return result;
}

static jstring utf8_java(JNIEnv *env, const char *s) { return utf8_java_n(env, s, strlen(s)); }
/* yyjson allocations participate in the same per-plugin/global limits as Lua. */
typedef union {
    size_t size;
    long double alignment;
    void *pointer;
} JsonHeader;
static void *json_malloc(void *ctx, size_t size) {
    if (size > SIZE_MAX - sizeof(JsonHeader))
        return NULL;
    JsonHeader *h = limited_alloc(ctx, NULL, 0, size + sizeof(*h));
    if (!h)
        return NULL;
    h->size = size + sizeof(*h);
    return h + 1;
}
static void json_free(void *ctx, void *p) {
    if (p) {
        JsonHeader *h = (JsonHeader *)p - 1;
        limited_alloc(ctx, h, h->size, 0);
    }
}
static void *json_realloc(void *ctx, void *p, size_t old_size, size_t size) {
    if (!p)
        return json_malloc(ctx, size);
    if (size > SIZE_MAX - sizeof(JsonHeader))
        return NULL;
    JsonHeader *h = (JsonHeader *)p - 1;
    h = limited_alloc(ctx, h, h->size, size + sizeof(*h));
    if (!h)
        return NULL;
    h->size = size + sizeof(*h);
    return h + 1;
}
static yyjson_alc json_allocator(Runtime *r) {
    yyjson_alc a = {json_malloc, json_realloc, json_free, r};
    return a;
}
static void mark_array(lua_State *L) {
    lua_rawgetp(L, LUA_REGISTRYINDEX, &json_array_key);
    lua_setmetatable(L, -2);
}
static int is_array(lua_State *L, int index) {
    int equal = 0;
    if (lua_getmetatable(L, index)) {
        lua_rawgetp(L, LUA_REGISTRYINDEX, &json_array_key);
        equal = lua_rawequal(L, -1, -2);
        lua_pop(L, 2);
    }
    return equal;
}
static void push_json(lua_State *L, yyjson_val *v, int depth) {
    tos_pattern_step(L);
    if (depth > 24)
        luaL_error(L, "JSON nesting exceeds 24");
    if (yyjson_is_null(v))
        lua_pushlightuserdata(L, &json_null_key);
    else if (yyjson_is_bool(v))
        lua_pushboolean(L, yyjson_get_bool(v));
    else if (yyjson_is_sint(v))
        lua_pushinteger(L, yyjson_get_sint(v));
    else if (yyjson_is_uint(v)) {
        uint64_t n = yyjson_get_uint(v);
        if (n > INT64_MAX)
            luaL_error(L, "JSON integer exceeds signed 64-bit range");
        lua_pushinteger(L, (lua_Integer)n);
    } else if (yyjson_is_real(v))
        lua_pushnumber(L, yyjson_get_real(v));
    else if (yyjson_is_str(v))
        lua_pushlstring(L, yyjson_get_str(v), yyjson_get_len(v));
    else if (yyjson_is_arr(v)) {
        lua_createtable(L, (int)yyjson_get_len(v), 0);
        mark_array(L);
        size_t i, n;
        yyjson_val *item;
        yyjson_arr_foreach(v, i, n, item) {
            push_json(L, item, depth + 1);
            lua_rawseti(L, -2, (lua_Integer)i + 1);
        }
    } else {
        lua_createtable(L, 0, (int)yyjson_get_len(v));
        size_t i, n;
        yyjson_val *key, *value;
        yyjson_obj_foreach(v, i, n, key, value) {
            lua_pushlstring(L, yyjson_get_str(key), yyjson_get_len(key));
            push_json(L, value, depth + 1);
            lua_rawset(L, -3);
        }
    }
}
typedef struct {
    yyjson_doc *read;
    yyjson_mut_doc *write;
    char *output;
} JsonWork;
static int decode_inner(lua_State *L) {
    JsonWork *w = lua_touserdata(L, 1);
    push_json(L, yyjson_doc_get_root(w->read), 0);
    return 1;
}
static int json_decode(lua_State *L) {
    size_t len;
    const char *s = luaL_checklstring(L, 1, &len);
    luaL_argcheck(L, len <= JSON_LIMIT, 1, "JSON input exceeds 1MB");
    yyjson_alc a = json_allocator(owner(L));
    yyjson_read_err err;
    JsonWork w = {0};
    w.read = yyjson_read_opts((char *)s, len, 0, &a, &err);
    if (!w.read)
        return luaL_error(L, "invalid JSON or memory limit: %s", err.msg ? err.msg : "allocation");
    lua_pushcfunction(L, decode_inner);
    lua_pushlightuserdata(L, &w);
    int status = lua_pcall(L, 1, 1, 0);
    yyjson_doc_free(w.read);
    if (status != LUA_OK)
        return lua_error(L);
    check_budget(L, 1);
    return 1;
}
static yyjson_mut_val *make_json(lua_State *L, yyjson_mut_doc *doc, int index, int depth, const void **seen) {
    tos_pattern_step(L);
    if (depth > 24)
        luaL_error(L, "JSON nesting exceeds 24");
    index = lua_absindex(L, index);
    yyjson_mut_val *result = NULL;
    switch (lua_type(L, index)) {
    case LUA_TNIL:
        result = yyjson_mut_null(doc);
        break;
    case LUA_TLIGHTUSERDATA:
        if (lua_touserdata(L, index) != &json_null_key)
            luaL_error(L, "invalid JSON value");
        result = yyjson_mut_null(doc);
        break;
    case LUA_TBOOLEAN:
        result = yyjson_mut_bool(doc, lua_toboolean(L, index));
        break;
    case LUA_TNUMBER:
        if (lua_isinteger(L, index))
            result = yyjson_mut_sint(doc, lua_tointeger(L, index));
        else {
            double d = lua_tonumber(L, index);
            if (!isfinite(d))
                luaL_error(L, "non-finite JSON number");
            result = yyjson_mut_real(doc, d);
        }
        break;
    case LUA_TSTRING: {
        size_t len;
        const char *s = lua_tolstring(L, index, &len);
        if (len > JSON_LIMIT)
            luaL_error(L, "JSON string exceeds 1MB");
        result = yyjson_mut_strn(doc, s, len);
        break;
    }
    case LUA_TTABLE: {
        const void *identity = lua_topointer(L, index);
        for (int i = 0; i < depth; i++)
            if (seen[i] == identity)
                luaL_error(L, "cyclic JSON table");
        seen[depth] = identity;
        size_t count = 0, length = lua_rawlen(L, index);
        int array = is_array(L, index) || length > 0;
        if (array) {
            lua_pushnil(L);
            while (lua_next(L, index)) {
                count++;
                if (!lua_isinteger(L, -2)) {
                    array = 0;
                    lua_pop(L, 2);
                    break;
                }
                lua_Integer k = lua_tointeger(L, -2);
                if (k < 1 || (uint64_t)k > length) {
                    array = 0;
                    lua_pop(L, 2);
                    break;
                }
                lua_pop(L, 1);
            }
            array = array && (count == length || count == 0);
        }
        result = array ? yyjson_mut_arr(doc) : yyjson_mut_obj(doc);
        if (!result)
            luaL_error(L, "JSON memory limit");
        if (array) {
            for (size_t i = 1; i <= length; i++) {
                lua_rawgeti(L, index, (lua_Integer)i);
                yyjson_mut_val *value = make_json(L, doc, -1, depth + 1, seen);
                lua_pop(L, 1);
                if (!yyjson_mut_arr_append(result, value))
                    luaL_error(L, "JSON memory limit");
            }
        } else {
            lua_pushnil(L);
            while (lua_next(L, index)) {
                if (lua_type(L, -2) != LUA_TSTRING)
                    luaL_error(L, "JSON object keys must be strings");
                size_t n;
                const char *s = lua_tolstring(L, -2, &n);
                yyjson_mut_val *key = yyjson_mut_strn(doc, s, n);
                yyjson_mut_val *value = make_json(L, doc, -1, depth + 1, seen);
                if (!key || !yyjson_mut_obj_add(result, key, value))
                    luaL_error(L, "JSON memory limit");
                lua_pop(L, 1);
            }
        }
        break;
    }
    default:
        luaL_error(L, "not a JSON value");
    }
    if (!result)
        luaL_error(L, "JSON memory limit");
    return result;
}
static int encode_inner(lua_State *L) {
    JsonWork *w = lua_touserdata(L, 1);
    const void *seen[25] = {0};
    yyjson_mut_doc_set_root(w->write, make_json(L, w->write, 2, 0, seen));
    yyjson_alc a = json_allocator(owner(L));
    size_t len;
    yyjson_write_err err;
    w->output = yyjson_mut_write_opts(w->write, 0, &a, &len, &err);
    if (!w->output)
        return luaL_error(L, "JSON encoding failed: %s", err.msg ? err.msg : "memory limit");
    if (len > JSON_LIMIT)
        return luaL_error(L, "JSON output exceeds 1MB");
    lua_pushlstring(L, w->output, len);
    return 1;
}
static int json_encode(lua_State *L) {
    yyjson_alc a = json_allocator(owner(L));
    JsonWork w = {0};
    w.write = yyjson_mut_doc_new(&a);
    if (!w.write)
        return luaL_error(L, "JSON memory limit");
    lua_pushcfunction(L, encode_inner);
    lua_pushlightuserdata(L, &w);
    lua_pushvalue(L, 1);
    int status = lua_pcall(L, 2, 1, 0);
    if (w.output)
        json_free(owner(L), w.output);
    yyjson_mut_doc_free(w.write);
    if (status != LUA_OK)
        return lua_error(L);
    check_budget(L, 1);
    return 1;
}

/* Typed JNI values. No source compilation or JSON serialization at the boundary. */
#define HOT_METHOD_COUNT 12
static const char *const hot_method_names[HOT_METHOD_COUNT] = {
    "time.now", "state.set", "state.get", "i18n.t", "config", "timer.add",
    "timer.cancel", "log", "store.get", "store.set", "device.mode", "locale",
};
static pthread_mutex_t init_lock = PTHREAD_MUTEX_INITIALIZER;
static struct {
    jclass object, map, list, map_type, list_type, string, number, boolean, long_cls, double_cls, step;
    jmethodID map_new, map_put, map_entries, map_size, iterator, has_next, next, entry_key, entry_value;
    jmethodID list_new, list_new_cap, list_add, list_get, list_size, long_value_of, double_new, number_long,
        number_double, bool_value, step_new;
    jobject bool_true, bool_false;
    jobjectArray empty_args;
    jstring hot_methods[HOT_METHOD_COUNT];
    volatile int ready;
} j;
static jclass global_class(JNIEnv *e, const char *name) {
    jclass local = (*e)->FindClass(e, name);
    jclass global = (*e)->NewGlobalRef(e, local);
    (*e)->DeleteLocalRef(e, local);
    return global;
}
static void init_java(JNIEnv *e) {
    if (j.ready)
        return;
    pthread_mutex_lock(&init_lock);
    if (j.ready) {
        pthread_mutex_unlock(&init_lock);
        return;
    }
    j.object = global_class(e, "java/lang/Object");
    j.map = global_class(e, "java/util/Map");
    j.list = global_class(e, "java/util/List");
    j.string = global_class(e, "java/lang/String");
    j.number = global_class(e, "java/lang/Number");
    j.boolean = global_class(e, "java/lang/Boolean");
    j.long_cls = global_class(e, "java/lang/Long");
    j.double_cls = global_class(e, "java/lang/Double");
    j.step = global_class(e, "moe/kiwi/thinkos/plugin/NativeLua$Step");
    jclass map_impl = global_class(e, "java/util/LinkedHashMap"),
           list_impl = global_class(e, "java/util/ArrayList");
    j.map_new = (*e)->GetMethodID(e, map_impl, "<init>", "()V");
    j.list_new = (*e)->GetMethodID(e, list_impl, "<init>", "()V");
    j.list_new_cap = (*e)->GetMethodID(e, list_impl, "<init>", "(I)V");
    // Retain concrete classes for construction; interface methods are valid on each instance.
    jclass map_interface = j.map, list_interface = j.list;
    j.map_type = j.map;
    j.list_type = j.list;
    j.map = map_impl;
    j.list = list_impl;
    j.map_put = (*e)->GetMethodID(e, map_interface, "put",
                                  "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    j.map_entries = (*e)->GetMethodID(e, map_interface, "entrySet", "()Ljava/util/Set;");
    j.map_size = (*e)->GetMethodID(e, map_interface, "size", "()I");
    jclass iterable = (*e)->FindClass(e, "java/lang/Iterable"),
           iter = (*e)->FindClass(e, "java/util/Iterator"), entry = (*e)->FindClass(e, "java/util/Map$Entry");
    j.iterator = (*e)->GetMethodID(e, iterable, "iterator", "()Ljava/util/Iterator;");
    j.has_next = (*e)->GetMethodID(e, iter, "hasNext", "()Z");
    j.next = (*e)->GetMethodID(e, iter, "next", "()Ljava/lang/Object;");
    j.entry_key = (*e)->GetMethodID(e, entry, "getKey", "()Ljava/lang/Object;");
    j.entry_value = (*e)->GetMethodID(e, entry, "getValue", "()Ljava/lang/Object;");
    j.list_add = (*e)->GetMethodID(e, list_interface, "add", "(Ljava/lang/Object;)Z");
    j.list_get = (*e)->GetMethodID(e, list_interface, "get", "(I)Ljava/lang/Object;");
    j.list_size = (*e)->GetMethodID(e, list_interface, "size", "()I");
    j.long_value_of = (*e)->GetStaticMethodID(e, j.long_cls, "valueOf", "(J)Ljava/lang/Long;");
    j.double_new = (*e)->GetMethodID(e, j.double_cls, "<init>", "(D)V");
    j.number_long = (*e)->GetMethodID(e, j.number, "longValue", "()J");
    j.number_double = (*e)->GetMethodID(e, j.number, "doubleValue", "()D");
    j.bool_value = (*e)->GetMethodID(e, j.boolean, "booleanValue", "()Z");
    jfieldID true_field = (*e)->GetStaticFieldID(e, j.boolean, "TRUE", "Ljava/lang/Boolean;");
    jfieldID false_field = (*e)->GetStaticFieldID(e, j.boolean, "FALSE", "Ljava/lang/Boolean;");
    jobject bt = (*e)->GetStaticObjectField(e, j.boolean, true_field);
    jobject bf = (*e)->GetStaticObjectField(e, j.boolean, false_field);
    j.bool_true = (*e)->NewGlobalRef(e, bt);
    j.bool_false = (*e)->NewGlobalRef(e, bf);
    (*e)->DeleteLocalRef(e, bt);
    (*e)->DeleteLocalRef(e, bf);
    jobjectArray ea = (*e)->NewObjectArray(e, 0, j.object, NULL);
    j.empty_args = (jobjectArray)(*e)->NewGlobalRef(e, ea);
    (*e)->DeleteLocalRef(e, ea);
    for (int i = 0; i < HOT_METHOD_COUNT; i++) {
        jstring s = (*e)->NewStringUTF(e, hot_method_names[i]);
        j.hot_methods[i] = (jstring)(*e)->NewGlobalRef(e, s);
        (*e)->DeleteLocalRef(e, s);
    }
    j.step_new = (*e)->GetMethodID(e, j.step, "<init>", "(IILjava/lang/String;JJJILjava/lang/String;JJ)V");
    (*e)->DeleteLocalRef(e, iterable);
    (*e)->DeleteLocalRef(e, iter);
    (*e)->DeleteLocalRef(e, entry);
    j.ready = 1;
    pthread_mutex_unlock(&init_lock);
    // Interface globals deliberately retained for instanceof checks.
}
static jstring cached_method_string(JNIEnv *e, const char *method, int *is_cached) {
    for (int i = 0; i < HOT_METHOD_COUNT; i++) {
        if (method[0] == hot_method_names[i][0] && strcmp(method, hot_method_names[i]) == 0) {
            if (is_cached) *is_cached = 1;
            return j.hot_methods[i];
        }
    }
    if (is_cached) *is_cached = 0;
    return (*e)->NewStringUTF(e, method);
}
static jobject lua_java(lua_State *L, int index, int depth, const void **seen) {
    tos_pattern_step(L);
    if (depth > 24)
        luaL_error(L, "host value nesting exceeds 24");
    Runtime *r = owner(L);
    JNIEnv *e = r->env;
    index = lua_absindex(L, index);
    switch (lua_type(L, index)) {
    case LUA_TNIL:
        return NULL;
    case LUA_TLIGHTUSERDATA:
        if (lua_touserdata(L, index) == &json_null_key)
            return NULL;
        break;
    case LUA_TBOOLEAN:
        return (*e)->NewLocalRef(e, lua_toboolean(L, index) ? j.bool_true : j.bool_false);
    case LUA_TNUMBER:
        return lua_isinteger(L, index)
                   ? (*e)->CallStaticObjectMethod(e, j.long_cls, j.long_value_of, (jlong)lua_tointeger(L, index))
                   : (*e)->NewObject(e, j.double_cls, j.double_new, (jdouble)lua_tonumber(L, index));
    case LUA_TSTRING: {
        size_t len;
        const char *s = lua_tolstring(L, index, &len);
        return utf8_java_n(e, s, len);
    }
    case LUA_TTABLE: {
        const void *identity = lua_topointer(L, index);
        for (int i = 0; i < depth; i++)
            if (seen[i] == identity)
                luaL_error(L, "cyclic host value");
        seen[depth] = identity;
        size_t count = 0, length = lua_rawlen(L, index);
        int array = is_array(L, index) || length > 0;
        if (array) {
            lua_pushnil(L);
            while (lua_next(L, index)) {
                count++;
                if (!lua_isinteger(L, -2)) {
                    array = 0;
                    lua_pop(L, 2);
                    break;
                }
                lua_Integer k = lua_tointeger(L, -2);
                if (k < 1 || (uint64_t)k > length) {
                    array = 0;
                    lua_pop(L, 2);
                    break;
                }
                lua_pop(L, 1);
            }
            array = array && (count == length || count == 0);
        }
        jobject out = array
                          ? (*e)->NewObject(e, j.list, j.list_new_cap, (jint)length)
                          : (*e)->NewObject(e, j.map, j.map_new);
        if (array) {
            for (size_t i = 1; i <= length; i++) {
                lua_rawgeti(L, index, i);
                jobject value = lua_java(L, -1, depth + 1, seen);
                lua_pop(L, 1);
                (*e)->CallBooleanMethod(e, out, j.list_add, value);
                if (value)
                    (*e)->DeleteLocalRef(e, value);
            }
        } else {
            lua_pushnil(L);
            while (lua_next(L, index)) {
                if (lua_type(L, -2) != LUA_TSTRING)
                    luaL_error(L, "host object keys must be strings");
                jobject key = lua_java(L, -2, depth + 1, seen), value = lua_java(L, -1, depth + 1, seen);
                jobject old = (*e)->CallObjectMethod(e, out, j.map_put, key, value);
                (*e)->DeleteLocalRef(e, key);
                if (value)
                    (*e)->DeleteLocalRef(e, value);
                if (old)
                    (*e)->DeleteLocalRef(e, old);
                lua_pop(L, 1);
            }
        }
        return out;
    }
    }
    luaL_error(L, "unsupported host value");
    return NULL;
}
static void push_java_string(lua_State *L, jstring text) {
    JNIEnv *e = owner(L)->env;
    jsize length = (*e)->GetStringLength(e, text);
    if (length == 0) {
        lua_pushliteral(L, "");
        return;
    }
    if (length <= 512) {
        jchar chars[512];
        char out[512 * 3];
        (*e)->GetStringRegion(e, text, 0, length, chars);
        size_t out_n = utf16_to_utf8(chars, length, out);
        lua_pushlstring(L, out, out_n);
        return;
    }
    jsize pos = 0;
    luaL_Buffer buffer;
    luaL_buffinitsize(L, &buffer, (size_t)length);
    while (pos < length) {
        jchar chars[2048];
        jsize n = length - pos;
        if (n > 2048)
            n = 2048;
        (*e)->GetStringRegion(e, text, pos, n, chars);
        if (n == 2048 && pos + n < length && chars[n - 1] >= 0xd800 && chars[n - 1] <= 0xdbff)
            n--;
        char *dst = luaL_prepbuffsize(&buffer, (size_t)n * 3);
        size_t out_n = utf16_to_utf8(chars, n, dst);
        luaL_addsize(&buffer, out_n);
        pos += n;
    }
    luaL_pushresult(&buffer);
}
static int java_lua(lua_State *L, jobject value, int depth) {
    tos_pattern_step(L);
    Runtime *r = owner(L);
    JNIEnv *e = r->env;
    if (depth > 24)
        luaL_error(L, "host value nesting exceeds 24");
    if (!value) {
        if (depth)
            lua_pushlightuserdata(L, &json_null_key);
        else
            lua_pushnil(L);
        return 0;
    }
    if ((*e)->IsInstanceOf(e, value, j.string)) {
        push_java_string(L, value);
        return 1;
    } else if ((*e)->IsInstanceOf(e, value, j.boolean)) {
        lua_pushboolean(L, (*e)->CallBooleanMethod(e, value, j.bool_value));
        return 0;
    } else if ((*e)->IsInstanceOf(e, value, j.number)) {
        if ((*e)->IsInstanceOf(e, value, j.double_cls))
            lua_pushnumber(L, (*e)->CallDoubleMethod(e, value, j.number_double));
        else
            lua_pushinteger(L, (*e)->CallLongMethod(e, value, j.number_long));
        return 0;
    } else if ((*e)->IsInstanceOf(e, value, j.list_type)) {
        int n = (*e)->CallIntMethod(e, value, j.list_size);
        lua_createtable(L, n, 0);
        mark_array(L);
        for (int i = 0; i < n; i++) {
            jobject item = (*e)->CallObjectMethod(e, value, j.list_get, i);
            java_lua(L, item, depth + 1);
            if (item)
                (*e)->DeleteLocalRef(e, item);
            lua_rawseti(L, -2, i + 1);
        }
        return 1;
    } else if ((*e)->IsInstanceOf(e, value, j.map_type)) {
        int n = (*e)->CallIntMethod(e, value, j.map_size);
        lua_createtable(L, 0, n);
        jobject entries = (*e)->CallObjectMethod(e, value, j.map_entries),
                iterator = (*e)->CallObjectMethod(e, entries, j.iterator);
        while ((*e)->CallBooleanMethod(e, iterator, j.has_next)) {
            jobject entry = (*e)->CallObjectMethod(e, iterator, j.next),
                    key = (*e)->CallObjectMethod(e, entry, j.entry_key),
                    item = (*e)->CallObjectMethod(e, entry, j.entry_value);
            java_lua(L, key, depth + 1);
            java_lua(L, item, depth + 1);
            lua_rawset(L, -3);
            if (item)
                (*e)->DeleteLocalRef(e, item);
            (*e)->DeleteLocalRef(e, key);
            (*e)->DeleteLocalRef(e, entry);
        }
        (*e)->DeleteLocalRef(e, iterator);
        (*e)->DeleteLocalRef(e, entries);
        return 1;
    } else
        luaL_error(L, "unsupported Java value");
    return 0;
}
static int invoke_host_inner(lua_State *L) {
    Runtime *r = owner(L);
    JNIEnv *e = r->env;
    check_budget(L, 0);
    const char *method = luaL_checkstring(L, 1);
    int count = lua_gettop(L) - 1;
    jobjectArray args = count == 0 ? j.empty_args : (*e)->NewObjectArray(e, count, j.object, NULL);
    const void *seen[25] = {0};
    for (int i = 0; i < count; i++) {
        jobject v = lua_java(L, i + 2, 0, seen);
        (*e)->SetObjectArrayElement(e, args, i, v);
        if (v)
            (*e)->DeleteLocalRef(e, v);
    }
    jstring name = cached_method_string(e, method, NULL);
    uint64_t before = cpu_nanos();
    check_budget_at(L, 1, before, nanos());
    jobject result = (*e)->CallObjectMethod(e, r->host, r->call, name, args, r->running ? r->running->id : 0);
    uint64_t after = cpu_nanos();
    {
        uint64_t spent = after - before;
        r->host_cpu += spent;
        r->host_calls++;
        if (spent > r->host_max_cpu) {
            r->host_max_cpu = spent;
            size_t length = strlen(method);
            if (length >= sizeof(r->host_max_method)) length = sizeof(r->host_max_method) - 1;
            memcpy(r->host_max_method, method, length);
            r->host_max_method[length] = '\0';
        }
        uint64_t room = HOST_CREDIT_NS - r->host_credit;
        uint64_t credit = spent < room ? spent : room;
        r->host_credit += credit;
        r->deadline += credit;
    }
    if ((*e)->ExceptionCheck(e)) {
        (*e)->ExceptionClear(e);
        return luaL_error(L, "host call rejected: %s", method);
    }
    int heavy = java_lua(L, result, 0);
    check_budget_at(L, 1, heavy ? cpu_nanos() : after, nanos());
    return 1;
}
static int invoke_host(lua_State *L) {
    JNIEnv *e = owner(L)->env;
    int n = lua_gettop(L);
    if ((*e)->PushLocalFrame(e, 64) < 0)
        return luaL_error(L, "JNI allocation failed");
    lua_pushcfunction(L, invoke_host_inner);
    lua_insert(L, 1);
    int status = lua_pcall(L, n, 1, 0);
    (*e)->PopLocalFrame(e, NULL);
    if (status != LUA_OK)
        return lua_error(L);
    return 1;
}
static int await_cont(lua_State *L, int status, lua_KContext ctx) { return lua_gettop(L); }
static int await_host(lua_State *L) {
    Runtime *r = owner(L);
    if (!r->running || r->running->co != L || !lua_isyieldable(L))
        return luaL_error(L, "async API requires a yieldable event");
    invoke_host(L);
    lua_settop(L, 0);
    r->running->waiting = 1;
    return lua_yieldk(L, 0, 0, await_cont);
}
static int text_load(lua_State *L) {
    size_t len;
    const char *s = luaL_checklstring(L, 1, &len);
    const char *name = luaL_optstring(L, 2, "plugin chunk");
    /* Inspect the arguments before loading pushes the compiled function. With three
       arguments that function occupies slot 4; it must not become its own _ENV. */
    int has_environment = lua_gettop(L) >= 4;
    uint64_t before = cpu_nanos();
    int status = luaL_loadbufferx(L, s, len, name, "t");
    owner(L)->compile_cpu += cpu_nanos() - before;
    if (status != LUA_OK) {
        lua_pushnil(L);
        lua_insert(L, -2);
        return 2;
    }
    if (has_environment) {
        lua_pushvalue(L, 4);
        lua_setupvalue(L, -2, 1);
    }
    return 1;
}
static int initialize(lua_State *L) {
    luaL_requiref(L, "_G", luaopen_base, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_STRLIBNAME, luaopen_string, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_TABLIBNAME, luaopen_table, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_MATHLIBNAME, luaopen_math, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_UTF8LIBNAME, luaopen_utf8, 1);
    lua_pop(L, 1);
    luaL_requiref(L, LUA_COLIBNAME, luaopen_coroutine, 1);
    lua_pop(L, 1);
    const char *removed[] = {"dofile", "loadfile", "collectgarbage", "print", NULL};
    for (int i = 0; removed[i]; i++) {
        lua_pushnil(L);
        lua_setglobal(L, removed[i]);
    }
    lua_pushcfunction(L, text_load);
    lua_setglobal(L, "load");
    lua_pushcfunction(L, safe_pcall);
    lua_setglobal(L, "pcall");
    lua_pushcfunction(L, safe_xpcall);
    lua_setglobal(L, "xpcall");
    lua_pushcfunction(L, invoke_host);
    lua_setglobal(L, "_host");
    lua_pushcfunction(L, await_host);
    lua_setglobal(L, "_await");
    lua_newtable(L);
    lua_pushliteral(L, "sealed JSON array");
    lua_setfield(L, -2, "__metatable");
    lua_rawsetp(L, LUA_REGISTRYINDEX, &json_array_key);
    lua_newtable(L);
    lua_pushcfunction(L, json_decode);
    lua_setfield(L, -2, "decode");
    lua_pushcfunction(L, json_encode);
    lua_setfield(L, -2, "encode");
    lua_pushlightuserdata(L, &json_null_key);
    lua_setfield(L, -2, "null");
    lua_setglobal(L, "_json");
    return 0;
}
JNIEXPORT jlong JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_create(JNIEnv *e, jobject self) {
    init_java(e);
    Runtime *r = calloc(1, sizeof(*r));
    if (!r)
        return 0;
    r->env = e;
    r->host = (*e)->NewGlobalRef(e, self);
    jclass cls = (*e)->GetObjectClass(e, self);
    r->call = (*e)->GetMethodID(e, cls, "call", "(Ljava/lang/String;[Ljava/lang/Object;I)Ljava/lang/Object;");
    (*e)->DeleteLocalRef(e, cls);
    r->L = lua_newstate(limited_alloc, r);
    if (!r->L) {
        (*e)->DeleteGlobalRef(e, r->host);
        free(r);
        return 0;
    }
    *(Runtime **)lua_getextraspace(r->L) = r;
    begin_slice(r);
    lua_pushcfunction(r->L, initialize);
    if (lua_pcall(r->L, 0, 0, 0) != LUA_OK) {
        lua_close(r->L);
        (*e)->DeleteGlobalRef(e, r->host);
        free(r);
        return 0;
    }
    // Automatic generational collection; compact() reclaims startup and idle garbage explicitly.
    lua_gc(r->L, LUA_GCGEN, 20, 60);
    lua_sethook(r->L, budget, LUA_MASKCOUNT, 1000);
    return (jlong)(intptr_t)r;
}
/* Process-wide bytecode cache strictly for the trusted OS bootstrap script.
   Untrusted plugin code and Lua load() remain text-only ("t"). */
typedef struct {
    char *data;
    size_t len, cap;
} DumpBuf;
static int dump_writer(lua_State *L, const void *p, size_t sz, void *ud) {
    DumpBuf *b = ud;
    if (sz == 0)
        return 0;
    if (b->len + sz > b->cap) {
        size_t next = b->cap ? b->cap * 2 : 16384;
        while (next < b->len + sz)
            next *= 2;
        if (next > 256 * 1024)
            return 1;
        char *buf = realloc(b->data, next);
        if (!buf)
            return 1;
        b->data = buf;
        b->cap = next;
    }
    memcpy(b->data + b->len, p, sz);
    b->len += sz;
    return 0;
}
static pthread_mutex_t bootstrap_bc_lock = PTHREAD_MUTEX_INITIALIZER;
static char *bootstrap_src_cache;
static size_t bootstrap_src_len;
static char *bootstrap_bc_cache;
static size_t bootstrap_bc_len;

static int load_bootstrap_cached(lua_State *co, const char *code, size_t code_size, const char *name) {
    pthread_mutex_lock(&bootstrap_bc_lock);
    if (bootstrap_bc_cache && code_size == bootstrap_src_len && memcmp(code, bootstrap_src_cache, code_size) == 0) {
        char *bc = bootstrap_bc_cache;
        size_t bc_len = bootstrap_bc_len;
        pthread_mutex_unlock(&bootstrap_bc_lock);
        return luaL_loadbufferx(co, bc, bc_len, name, "b");
    }
    pthread_mutex_unlock(&bootstrap_bc_lock);
    int status = luaL_loadbufferx(co, code, code_size, name, "t");
    if (status == LUA_OK && code_size <= 65536) {
        DumpBuf dump = {0};
        if (lua_dump(co, dump_writer, &dump, 1) == 0 && dump.len > 0) {
            char *src_copy = malloc(code_size);
            if (src_copy) {
                memcpy(src_copy, code, code_size);
                pthread_mutex_lock(&bootstrap_bc_lock);
                if (!bootstrap_bc_cache) {
                    bootstrap_src_cache = src_copy;
                    bootstrap_src_len = code_size;
                    bootstrap_bc_cache = dump.data;
                    bootstrap_bc_len = dump.len;
                    src_copy = NULL;
                    dump.data = NULL;
                }
                pthread_mutex_unlock(&bootstrap_bc_lock);
                free(src_copy);
            }
        }
        free(dump.data);
    }
    return status;
}

typedef struct {
    const char *code, *name;
    size_t code_size;
    int ref;
    jobjectArray args;
    const char *entry;
    Task *task;
} Prepare;
static int prepare(lua_State *L) {
    Prepare *p = lua_touserdata(L, 1);
    Runtime *r = owner(L);
    lua_State *co;
    if (r->co_pool_count > 0) {
        PooledCo pooled = r->co_pool[--r->co_pool_count];
        co = pooled.co;
        p->task->co = co;
        p->task->ref = pooled.ref;
        lua_sethook(co, budget, LUA_MASKCOUNT, 1000);
    } else {
        co = lua_newthread(L);
        p->task->co = co;
        p->task->ref = luaL_ref(L, LUA_REGISTRYINDEX);
    }
    if (p->code) {
        int status = strcmp(p->name, "@runtime/bootstrap") == 0
                         ? load_bootstrap_cached(co, p->code, p->code_size, p->name)
                         : luaL_loadbufferx(co, p->code, p->code_size, p->name, "t");
        if (status != LUA_OK) {
            lua_xmove(co, L, 1);
            return lua_error(L);
        }
    } else {
        int ref = strcmp(p->entry, "dispatch") == 0 ? r->dispatch_ref : r->timer_ref;
        lua_rawgeti(co, LUA_REGISTRYINDEX, ref);
        if (!lua_isfunction(co, -1))
            return luaL_error(L, "unbound runtime entry");
    }
    return 0;
}
static int push_args(lua_State *L) {
    Prepare *p = lua_touserdata(L, 1);
    Runtime *r = owner(L);
    JNIEnv *e = r->env;
    int n = p->args ? (*e)->GetArrayLength(e, p->args) : 0;
    lua_settop(L, 0);
    for (int i = 0; i < n; i++) {
        jobject arg = (*e)->GetObjectArrayElement(e, p->args, i);
        java_lua(L, arg, 0);
        if (arg)
            (*e)->DeleteLocalRef(e, arg);
    }
    return n;
}
static const char *error_text(lua_State *L) {
    const char *s = lua_tostring(L, -1);
    return s ? s : "Lua error";
}
static jobject step_result(Runtime *r, Task *t, int status, const char *message, uint64_t cpu,
                           uint64_t wall) {
    JNIEnv *e = r->env;
    jstring msg = message ? utf8_java(e, message) : NULL;
    int method_cached = 0;
    jstring method = r->host_max_method[0] ? cached_method_string(e, r->host_max_method, &method_cached) : NULL;
    jobject result =
        (*e)->NewObject(e, j.step, j.step_new, t ? t->id : 0, status, msg, (jlong)cpu, (jlong)wall,
                       (jlong)(r->host_cpu / 1000), (jint)r->host_calls, method,
                       (jlong)(r->host_max_cpu / 1000), (jlong)(r->compile_cpu / 1000));
    if (msg)
        (*e)->DeleteLocalRef(e, msg);
    if (method && !method_cached)
        (*e)->DeleteLocalRef(e, method);
    return result;
}
static void release_task(Runtime *r, Task *t) {
    if (t->co && lua_status(t->co) == LUA_OK && !r->exhausted && !r->memory_limit && r->co_pool_count < CO_POOL_MAX &&
        lua_closethread(t->co, r->L) == LUA_OK) {
        r->co_pool[r->co_pool_count].co = t->co;
        r->co_pool[r->co_pool_count].ref = t->ref;
        r->co_pool_count++;
    } else {
        if (t->co)
            lua_settop(t->co, 0);
        luaL_unref(r->L, LUA_REGISTRYINDEX, t->ref);
    }
    memset(t, 0, sizeof(*t));
}
static jobject resume_task(Runtime *r, Task *t, Prepare *p, int fresh) {
    uint64_t cpu = cpu_nanos(), wall = nanos();
    begin_slice_at(r, cpu, wall);
    r->running = t;
    t->waiting = 0;
    lua_State *co = t->co;
    int argc = 0, status = LUA_OK, results = 0;
    if (p->args) {
        // Argument conversion is protected on the root state, then moved to coroutine.
        lua_settop(r->L, 0);
        lua_pushcfunction(r->L, push_args);
        lua_pushlightuserdata(r->L, p);
        status = lua_pcall(r->L, 1, LUA_MULTRET, 0);
        if (status == LUA_OK) {
            argc = lua_gettop(r->L);
            lua_xmove(r->L, co, argc);
        }
    }
    if (status == LUA_OK)
        status = lua_resume(co, NULL, argc, &results);
    uint64_t end_cpu = cpu_nanos(), end_wall = nanos();
    if (r->memory_limit)
        r->exhausted = MEMORY_ERROR;
    if (!r->exhausted && end_cpu >= r->deadline)
        r->exhausted = CPU_ERROR;
    if (!r->exhausted && end_wall >= r->wall_deadline)
        r->exhausted = WALL_ERROR;
    int kind = status == LUA_OK       ? DONE
               : status == LUA_YIELD  ? (t->waiting ? WAITING : YIELD_ERROR)
               : status == LUA_ERRMEM ? MEMORY_ERROR
                                      : SCRIPT_ERROR;
    if (r->exhausted)
        kind = r->exhausted;
    const char *message = NULL;
    if (kind == CPU_ERROR)
        message = "plugin CPU budget exceeded";
    else if (kind == WALL_ERROR)
        message = "plugin wall budget exceeded (200ms)";
    else if (kind == MEMORY_ERROR)
        message = "plugin memory budget exceeded";
    else if (kind == YIELD_ERROR)
        message = "unexpected coroutine yield";
    else if (kind == SCRIPT_ERROR)
        message = error_text(status == LUA_OK ? co : (lua_gettop(r->L) ? r->L : co));
    jobject result = step_result(r, t, kind, message, (end_cpu - cpu) / 1000, (end_wall - wall) / 1000);
    r->running = NULL;
    if (kind != WAITING)
        release_task(r, t);
    lua_settop(r->L, 0);
    return result;
}
JNIEXPORT jobject JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_start(JNIEnv *e, jobject self, jlong handle,
                                                                       jstring entry, jobjectArray args,
                                                                       jstring source, jstring label) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    r->env = e;
    Task *t = NULL;
    for (int i = 0; i < MAX_TASKS; i++)
        if (!r->tasks[i].id) {
            t = &r->tasks[i];
            break;
        }
    if (!t)
        return step_result(r, NULL, MEMORY_ERROR, "maximum 64 suspended events", 0, 0);
    t->id = ++r->next_task;
    char name_stack[384], method_stack[64];
    size_t code_size = 0;
    char *name = label ? java_utf8_short(e, label, name_stack, sizeof(name_stack), NULL) : NULL,
         *code = source ? java_utf8_n(e, source, &code_size) : NULL,
         *method = entry ? java_utf8_short(e, entry, method_stack, sizeof(method_stack), NULL) : NULL;
    if ((source && !code) || (label && !name) || (entry && !method)) {
        free(code);
        if (name != name_stack) free(name);
        if (method != method_stack) free(method);
        memset(t, 0, sizeof(*t));
        return step_result(r, NULL, MEMORY_ERROR, "native string allocation failed", 0, 0);
    }
    Prepare p = {.code = code,
                 .code_size = code_size,
                 .name = name ? name : "plugin",
                 .args = args,
                 .entry = method,
                 .task = t};
    // Fast path for bound event/timer dispatch when a pooled coroutine is ready.
    if (!code && method && r->co_pool_count > 0) {
        int ref = strcmp(method, "dispatch") == 0 ? r->dispatch_ref : r->timer_ref;
        if (method != method_stack) free(method);
        if (name != name_stack) free(name);
        PooledCo pooled = r->co_pool[--r->co_pool_count];
        t->co = pooled.co;
        t->ref = pooled.ref;
        lua_sethook(t->co, budget, LUA_MASKCOUNT, 1000);
        lua_rawgeti(t->co, LUA_REGISTRYINDEX, ref);
        if (!lua_isfunction(t->co, -1)) {
            jobject out = step_result(r, t, SCRIPT_ERROR, "unbound runtime entry", 0, 0);
            release_task(r, t);
            return out;
        }
        return resume_task(r, t, &p, 1);
    }
    begin_slice(r);
    lua_settop(r->L, 0);
    lua_pushcfunction(r->L, prepare);
    lua_pushlightuserdata(r->L, &p);
    int status = lua_pcall(r->L, 1, 0, 0);
    if (name != name_stack) free(name);
    free(code);
    if (method != method_stack) free(method);
    if (status != LUA_OK) {
        jobject out =
            step_result(r, t, status == LUA_ERRMEM ? MEMORY_ERROR : SCRIPT_ERROR, error_text(r->L), 0, 0);
        if (t->co)
            release_task(r, t);
        else
            memset(t, 0, sizeof(*t));
        lua_settop(r->L, 0);
        return out;
    }
    return resume_task(r, t, &p, 1);
}
JNIEXPORT jobject JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_resume(JNIEnv *e, jobject self, jlong handle,
                                                                        jint id, jobjectArray args) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    r->env = e;
    for (int i = 0; i < MAX_TASKS; i++)
        if (r->tasks[i].id == id) {
            Prepare p = {.args = args};
            return resume_task(r, &r->tasks[i], &p, 0);
        }
    return step_result(r, NULL, SCRIPT_ERROR, "cancelled or unknown event", 0, 0);
}
JNIEXPORT void JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_bind(JNIEnv *e, jobject self, jlong handle) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    lua_getglobal(r->L, "_dispatch");
    r->dispatch_ref = luaL_ref(r->L, LUA_REGISTRYINDEX);
    lua_getglobal(r->L, "_timer");
    r->timer_ref = luaL_ref(r->L, LUA_REGISTRYINDEX);
    lua_pushnil(r->L);
    lua_setglobal(r->L, "_dispatch");
    lua_pushnil(r->L);
    lua_setglobal(r->L, "_timer");
}
JNIEXPORT void JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_cancel(JNIEnv *e, jobject self, jlong handle,
                                                                     jint id) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    for (int i = 0; i < MAX_TASKS; i++)
        if (r->tasks[i].id == id) {
            release_task(r, &r->tasks[i]);
            break;
        }
}
JNIEXPORT void JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_compact(JNIEnv *e, jobject self, jlong handle) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    while (r->co_pool_count > 0) {
        PooledCo pooled = r->co_pool[--r->co_pool_count];
        luaL_unref(r->L, LUA_REGISTRYINDEX, pooled.ref);
    }
    lua_gc(r->L, LUA_GCCOLLECT, 0);
    lua_gc(r->L, LUA_GCGEN, 20, 60);
}
JNIEXPORT jlong JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_memory(JNIEnv *e, jobject self, jlong handle) {
    return (jlong)((Runtime *)(intptr_t)handle)->used;
}
JNIEXPORT void JNICALL Java_moe_kiwi_thinkos_plugin_NativeLua_destroy(JNIEnv *e, jobject self, jlong handle) {
    Runtime *r = (Runtime *)(intptr_t)handle;
    r->co_pool_count = 0;
    lua_sethook(r->L, NULL, 0, 0);
    lua_close(r->L);
    (*e)->DeleteGlobalRef(e, r->host);
    free(r);
}
