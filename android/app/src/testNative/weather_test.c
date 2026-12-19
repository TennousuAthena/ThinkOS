/* Deterministic production weather tests using the real sandbox allocator, hooks and JSON codec. */
#include <assert.h>
#include <stdio.h>
#define TOS_NATIVE_TEST 1
#include "../main/cpp/tos_bridge.c"

static uint64_t started;
static size_t peak;
static void *tracking_alloc(void *ud, void *p, size_t old, size_t next) {
    void *result = limited_alloc(ud, p, old, next);
    Runtime *r = ud;
    if (r->used > peak) peak = r->used;
    return result;
}
static int test_begin(lua_State *L) {
    lua_gc(L, LUA_GCCOLLECT);
    begin_slice(owner(L));
    peak = owner(L)->used;
    started = cpu_nanos();
    return 0;
}
static int test_end(lua_State *L) {
    Runtime *r = owner(L);
    double cpu = (cpu_nanos() - started) / 1e6;
    assert(!r->exhausted && cpu < 50 && peak < 1024 * 1024);
    printf("PASS weather %s (%.3f ms, %zu bytes retained, %zu bytes peak)\n", luaL_checkstring(L, 1), cpu, r->used, peak);
    return 0;
}
static char *read_file(const char *path, long *size) {
    FILE *file = fopen(path, "rb"); assert(file);
    fseek(file, 0, SEEK_END); *size = ftell(file); rewind(file);
    char *data = malloc(*size + 1); assert(data && fread(data, 1, *size, file) == (size_t)*size);
    fclose(file); return data;
}
static void source(lua_State *L, const char *global, const char *path) {
    long size; char *data = read_file(path, &size);
    lua_pushlstring(L, data, size); lua_setglobal(L, global); free(data);
}
/* plugin_file(name) and fixture_file(name): a file of the plugin under test, and a sample answer. Names are plain relative paths. */
static const char *plugin_dir, *fixture_dir;
static int file_in(lua_State *L, const char *dir) {
    const char *name = luaL_checkstring(L, 1);
    luaL_argcheck(L, name[0] != '/' && !strstr(name, ".."), 1, "plain relative path");
    char path[1024]; snprintf(path, sizeof(path), "%s/%s", dir, name);
    long size; char *data = read_file(path, &size);
    lua_pushlstring(L, data, size); free(data); return 1;
}
static int plugin_file(lua_State *L) { return file_in(L, plugin_dir); }
static int fixture_file(lua_State *L) { return file_in(L, fixture_dir); }
int main(int argc, char **argv) {
    assert(argc == 4);   /* test.lua, the plugin directory, the directory of sample answers */
    plugin_dir = argv[2]; fixture_dir = argv[3];
    Runtime *r = calloc(1, sizeof(*r));
    r->L = lua_newstate(tracking_alloc, r); assert(r->L);
    *(Runtime **)lua_getextraspace(r->L) = r;
    lua_pushcfunction(r->L, initialize); assert(lua_pcall(r->L, 0, 0, 0) == LUA_OK);
    lua_pushcfunction(r->L, plugin_file); lua_setglobal(r->L, "plugin_file");
    lua_pushcfunction(r->L, fixture_file); lua_setglobal(r->L, "fixture_file");
    lua_pushcfunction(r->L, test_begin); lua_setglobal(r->L, "test_begin");
    lua_pushcfunction(r->L, test_end); lua_setglobal(r->L, "test_end");
    lua_sethook(r->L, budget, LUA_MASKCOUNT, 1000); begin_slice(r);
    source(r->L, "test_source", argv[1]); lua_getglobal(r->L, "test_source");
    size_t length; const char *code = lua_tolstring(r->L, -1, &length);
    assert(luaL_loadbufferx(r->L, code, length, "weather_test", "t") == LUA_OK);
    if (lua_pcall(r->L, 0, 0, 0) != LUA_OK) { fprintf(stderr, "%s\n", lua_tostring(r->L, -1)); return 1; }
    lua_close(r->L); free(r); assert(total_used == 0);
    return 0;
}
