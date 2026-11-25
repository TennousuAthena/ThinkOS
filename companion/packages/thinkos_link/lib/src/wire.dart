import 'dart:convert';

Never _invalid() => throw const FormatException('Invalid Link field');

String wireString(
  Object? value, {
  int minimum = 0,
  int? maxBytes,
  String? pattern,
  Set<String>? allowed,
}) {
  if (value is! String || value.runes.length < minimum) _invalid();
  if (maxBytes != null && utf8.encode(value).length > maxBytes) _invalid();
  if (allowed != null && !allowed.contains(value)) _invalid();
  if (pattern != null &&
      RegExp(pattern).matchAsPrefix(value)?.end != value.length)
    _invalid();
  return value;
}

int wireInt(Object? value, int minimum, [int? maximum]) {
  if (value is! int || value < minimum || (maximum != null && value > maximum))
    _invalid();
  return value;
}

bool wireBool(Object? value) => value is bool ? value : _invalid();
Map<String, Object?> wireObject(Object? value) =>
    value is Map<String, Object?> ? value : _invalid();
Object? wireField(Map<String, Object?> json, String key) =>
    json.containsKey(key) ? json[key] : _invalid();
T? wireNullable<T>(Object? value, T Function(Object) read) =>
    value == null ? null : read(value);
List<T> wireList<T>(Object? value, int? maximum, T Function(Object?) read) {
  if (value is! List || (maximum != null && value.length > maximum)) _invalid();
  return value.map(read).toList(growable: false);
}
