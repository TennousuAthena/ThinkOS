part of 'client.dart';

extension LinkSettings on ThinkosLink {
  Future<List<LinkSettingsScope>> settingsScopes({String? language}) async =>
      LinkSettingsList.fromJson(
        await _json('GET', 'settings', language: language),
      ).scopes;

  Future<LinkSettingsPage> settingsPage(
    String scope, {
    String? language,
  }) async => LinkSettingsPage.fromJson(
    await _json(
      'GET',
      linkRoute('settings', scope),
      language: language,
      maximum: 2 << 20,
    ),
  );

  Future<LinkSettingsPage> changeSettings(
    String scope,
    String rev,
    Map<String, Object?> values, {
    String? language,
  }) async => LinkSettingsPage.fromJson(
    await _json(
      'PATCH',
      linkRoute('settings', scope),
      body: LinkSettingsPatch(values: values).toJson(),
      revision: rev,
      language: language,
      maximum: 2 << 20,
    ),
  );

  Future<LinkSettingsPage> resetSettings(
    String scope,
    String rev, {
    List<String>? keys,
    String? language,
  }) async => LinkSettingsPage.fromJson(
    await _json(
      'POST',
      linkRoute('settings', scope, 'reset'),
      body: LinkSettingsReset(keys: keys).toJson(),
      revision: rev,
      language: language,
      maximum: 2 << 20,
    ),
  );

  Future<List<LinkSettingOption>> settingChoices(
    String source, {
    String? language,
  }) async => LinkSettingChoices.fromJson(
    await _json(
      'GET',
      linkRoute('choices', source),
      language: language,
      maximum: 2 << 20,
    ),
  ).items;

  Future<LinkPlaceResults> searchPlaces(
    String query, {
    String? language,
  }) async => LinkPlaceResults.fromJson(
    await _json(
      'POST',
      'location/search',
      body: LinkLocationQuery(query: query).toJson(),
      language: language,
      timeout: const Duration(seconds: 40),
    ),
  );

  Future<LinkSettingsRevision> selectPlace(
    String rev,
    LinkPlaceSelection selection, {
    String? language,
  }) async => LinkSettingsRevision.fromJson(
    await _json(
      'POST',
      'location',
      body: selection.toJson(),
      revision: rev,
      language: language,
    ),
  );

  Future<LinkSettingsPage> editSettings(
    LinkSettingsPage original,
    Iterable<String>? keys,
    Future<LinkSettingsPage> Function(String rev) write,
    Future<bool> Function(LinkSettingsPage current, List<String> changed)
    resolve, {
    String? language,
  }) async {
    var base = original;
    for (var attempt = 0; attempt < 4; attempt++) {
      try {
        return await write(base.rev);
      } on LinkProblem catch (error) {
        if (error.status != 412) rethrow;
        final current = await settingsPage(original.scope, language: language);
        Map<String, Map<String, Object?>> own(LinkSettingsPage page) => {
          for (final field in page.fields)
            if (field['deviceOnly'] != true &&
                (field['scope'] ?? page.scope) == page.scope)
              field['key'] as String: field,
        };
        final before = own(base), after = own(current);
        final affected = keys?.toSet() ?? {...before.keys, ...after.keys};
        final changed = affected.where((key) {
          final old = before[key], fresh = after[key];
          if (old == null || fresh == null) return true;
          if (old['secret'] == true &&
              (old['set'] == true || fresh['set'] == true))
            return true;
          return old['value'] != fresh['value'] ||
              old['overridden'] != fresh['overridden'] ||
              jsonEncode(old['place']) != jsonEncode(fresh['place']);
        }).toList();
        if (changed.isNotEmpty && !await resolve(current, changed))
          return current;
        base = current;
      }
    }
    throw LinkProblem('rev_mismatch', status: 412, rev: base.rev);
  }
}
