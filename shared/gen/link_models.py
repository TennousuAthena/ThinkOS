import argparse
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SPEC = json.loads((ROOT / 'shared/protocol/schema/link/v1.json').read_text())
DECK = json.loads((ROOT / 'shared/schema/deck/v1.json').read_text())
DEFS = {**DECK['$defs'], **SPEC['$defs']}
KT = ROOT / 'android/app/src/main/java/moe/kiwi/thinkos/link/LinkModels.kt'
DART = ROOT / 'companion/packages/thinkos_link/lib/src/link_models.dart'


def literal(value):
    return json.dumps(value, ensure_ascii=False)


def node_info(node):
    if 'anyOf' in node:
        value, empty = node['anyOf']
        assert empty == {'type': 'null'}
        return (*node_info(value)[:2], True)
    if '$ref' in node:
        key = node['$ref'].split('#/$defs/')[1]
        resolved = DEFS[key]
        return resolved, ('Link' + key if 'properties' in resolved else None), False
    return node, None, False


def field_type(node, dart):
    schema, model, nullable = node_info(node)
    kind = schema.get('type')
    if model:
        name = model
    elif kind == 'array':
        name = 'List<' + field_type(schema['items'], dart) + '>'
    else:
        names = {'string': ('String', 'String'), 'integer': ('Long', 'int'), 'boolean': ('Boolean', 'bool'),
                 'object': ('JSONObject', 'Map<String, Object?>'), None: ('Any', 'Object')}
        name = names[kind][dart]
    return name + ('?' if nullable or kind is None else '')


def decode(node, source, dart):
    schema, model, nullable = node_info(node)
    if nullable:
        nested = decode(node['anyOf'][0], 'item', dart)
        return f'wireNullable({source}, (item) => {nested})' if dart else f'wireNullable({source}) {{ item -> {nested} }}'
    if model:
        return f'{model}.fromJson(wireObject({source}))'
    kind = schema.get('type')
    if kind == 'string':
        options = []
        def option(key, value):
            options.append(key + (': ' if dart else ' = ') + value)
        if schema.get('minLength'): option('minimum', str(schema['minLength']))
        if 'x-maxUtf8Bytes' in schema: option('maxBytes', str(schema['x-maxUtf8Bytes']))
        if 'pattern' in schema:
            regex = schema['pattern']
            option('pattern', ("r'" + regex + "'") if dart else literal(regex).replace('$', '\\$'))
        values = schema.get('enum', [schema['const']] if 'const' in schema else [])
        if values:
            items = ', '.join(map(literal, values))
            option('allowed', ('const {'+items+'}') if dart else ('setOf('+items+')'))
        return 'wireString(' + ', '.join([source, *options]) + ')'
    if kind == 'integer':
        return f'wireInt({source}, {schema.get("minimum", 0)}' + (f', {schema["maximum"]}' if 'maximum' in schema else '') + ')'
    if kind == 'array':
        nested = decode(schema['items'], 'item', dart)
        limit = str(schema['maxItems']) if 'maxItems' in schema else 'null'
        return f'wireList({source}, {limit}, (item) => {nested})' if dart else f'wireList({source}, {limit}) {{ item -> {nested} }}'
    return {'boolean': f'wireBool({source})', 'object': f'wireObject({source})', None: source}[kind]


def encode(node, source, dart):
    schema, model, nullable = node_info(node)
    if model:
        return source + ('?' if nullable else '') + '.toJson()'
    if schema.get('type') == 'array':
        value = encode(schema['items'], 'item', dart)
        if dart:
            return source if value == 'item' else f'{source}.map((item) => {value}).toList()'
        return f'JSONArray().apply {{ {source}.forEach {{ item -> put({value}) }} }}'
    return source


def render_model(key, schema, dart):
    name = 'Link' + key
    props = schema['properties']
    required = set(schema['required'])
    fields, readers, writers, params = [], [], [], []
    for field, node in props.items():
        opt = field not in required
        typ = field_type(node, dart)
        if opt and not typ.endswith('?'): typ += '?'
        tag = literal(field)
        if dart:
            fields.append(f'  final {typ} {field};')
            params.append(('required ' if not opt else '') + 'this.' + field)
            value = decode(node, f'json[{tag}]', True)
            if opt: value = f'json.containsKey({tag}) ? {value} : null'
            elif node_info(node)[2]: value = decode(node, f'wireField(json, {tag})', True)
            readers.append(f'    {field}: {value},')
            encoded = encode(node, field, True)
            if opt and node_info(node)[0].get('type') == 'array' and encoded != field:
                encoded = encoded.replace(field + '.map(', field + '?.map(', 1)
            if opt and node_info(node)[1] and not node_info(node)[2]:
                encoded = field + '?.toJson()'
            writers.append('    ' + (f'if ({field} != null) ' if opt else '') + f'{tag}: {encoded},')
        else:
            fields.append(f'    val `{field}`: {typ}' + (' = null' if opt else '') + ',')
            value = decode(node, f'json.get({tag})', False)
            if opt: value = f'if (json.has({tag})) {value} else null'
            readers.append(f'            `{field}` = {value},')
            encoded = encode(node, f'this@{name}.`{field}`', False)
            if node_info(node)[2]: encoded += ' ?: JSONObject.NULL'
            writers.append('        ' + (f'if (this@{name}.`{field}` != null) ' if opt else '') + f'put({tag}, {encoded})')
    if dart:
        return '\n'.join([f'final class {name} {{', *fields, '  const '+name+'({'+', '.join(params)+'});',
                          f'  factory {name}.fromJson(Map<String, Object?> json) => {name}(', *readers, '  );',
                          '  Map<String, Object?> toJson() => {', *writers, '  };', '}'])
    return '\n'.join([f'internal data class {name}(', *fields, ') {', '    companion object {',
                      f'        fun fromJson(json: JSONObject) = {name}(', *readers, '        )', '    }',
                      '    fun toJson() = JSONObject().apply {', *writers, '    }', '}'])


def generate(dart):
    parser = argparse.ArgumentParser()
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    out = DART if dart else KT
    head = "import 'wire.dart';" if dart else 'package moe.kiwi.thinkos.link\n\nimport org.json.JSONArray\nimport org.json.JSONObject'
    constants = [('  static const int ' + key + ' = ' + str(value) + ';') if dart else ('    const val ' + key + ' = ' + str(value))
                 for key, value in SPEC['x-limits'].items()]
    limits = '\n'.join(['abstract final class LinkLimits {' if dart else 'internal object LinkLimits {', *constants, '}'])
    parts = [head, limits] + [render_model(key, schema, dart) for key, schema in DEFS.items() if 'properties' in schema]
    content = '\n\n'.join(parts) + '\n'
    if args.check:
        if not out.is_file() or out.read_text() != content: raise SystemExit(f'Generated file differs: {out.relative_to(ROOT)}')
    else:
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(content)
    print(out.relative_to(ROOT))
