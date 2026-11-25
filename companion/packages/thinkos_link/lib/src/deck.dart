part of 'client.dart';

extension DeckClient on ThinkosLink {
  Future<LinkDeckDescription> deck({String? language}) async =>
      LinkDeckDescription.fromJson(
        await _json('GET', 'deck', language: language),
      );

  Future<LinkDeckDescription> putDeck(
    String rev,
    LinkDeckConfig config, {
    String? language,
  }) async => LinkDeckDescription.fromJson(
    await _json(
      'PUT',
      'deck',
      revision: rev,
      body: config.toJson(),
      language: language,
    ),
  );

  Future<LinkDeckDescription> resetDeck(String rev, {String? language}) async =>
      LinkDeckDescription.fromJson(
        await _json('DELETE', 'deck', revision: rev, language: language),
      );

  Future<LinkDeckDescription> editDeck(
    LinkDeckDescription original,
    LinkDeckConfig? desired, {
    required Future<bool> Function(List<String>) resolve,
    String? language,
  }) async {
    Map<String, Object?> fields(LinkDeckDescription value) => {
      'order': value.order,
      'hidden': value.hidden,
      ...value.roles.toJson(),
    };
    final changes = <String, Object?>{
      if (desired?.order != null) 'order': desired!.order,
      if (desired?.hidden != null) 'hidden': desired!.hidden,
      ...?desired?.roles?.toJson(),
    };
    var base = original;
    for (var attempt = 0; attempt < 4; attempt++) {
      final merged = {...fields(base), ...changes};
      try {
        if (desired == null)
          return await resetDeck(base.rev, language: language);
        final roles = Map.of(merged)
          ..remove('order')
          ..remove('hidden');
        return await putDeck(
          base.rev,
          LinkDeckConfig(
            order: merged['order'] as List<String>,
            hidden: merged['hidden'] as List<String>,
            roles: LinkDeckRoles.fromJson(roles),
          ),
          language: language,
        );
      } on LinkProblem catch (error) {
        if (error.status != 412) rethrow;
        final fresh = await deck(language: language);
        final oldValues = fields(base), newValues = fields(fresh);
        final keys = desired == null
            ? {...oldValues.keys, ...newValues.keys}
            : changes.keys;
        final changed = keys
            .where(
              (key) =>
                  jsonEncode(oldValues[key]) != jsonEncode(newValues[key]) &&
                  (desired == null ||
                      jsonEncode(changes[key]) != jsonEncode(newValues[key])),
            )
            .toList();
        if (changed.isNotEmpty && !await resolve(changed)) return fresh;
        base = fresh;
      }
    }
    throw LinkProblem('rev_mismatch', status: 412, rev: base.rev);
  }
}
