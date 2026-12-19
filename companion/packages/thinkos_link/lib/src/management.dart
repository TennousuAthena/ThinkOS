part of 'client.dart';

extension ManagementClient on ThinkosLink {
  Future<LinkPluginList> plugins({String? language}) async =>
      LinkPluginList.fromJson(
        await _json(
          'GET',
          'plugins',
          language: language,
          maximum: LinkLimits.backupBytes,
        ),
      );

  Future<LinkPluginCatalog> pluginCatalog({
    String? language,
    String query = '',
    String tag = '',
    int offset = 0,
    int limit = 50,
    bool refresh = false,
  }) async => LinkPluginCatalog.fromJson(
    await _json(
      'GET',
      'plugins/catalog',
      language: language,
      maximum: LinkLimits.backupBytes,
      timeout: const Duration(seconds: 32),
      query: {
        if (query.isNotEmpty) 'query': query,
        if (tag.isNotEmpty) 'tag': tag,
        'offset': offset.toString(),
        'limit': limit.toString(),
        if (refresh) 'refresh': '1',
      },
    ),
  );

  Future<void> installPlugin(
    String id, {
    required bool update,
    LinkPluginConsent? consent,
    String? language,
  }) async {
    await _json(
      'POST',
      linkRoute('plugins', id, update ? 'update' : 'install'),
      language: language,
      timeout: const Duration(seconds: 32),
      body: LinkPluginInstall(consent: consent).toJson(),
    );
  }

  Future<void> pluginAuto(String id, bool on) async {
    await _json(
      'PUT',
      linkRoute('plugins', id, 'auto'),
      body: LinkPluginAuto(on: on).toJson(),
      maximum: LinkLimits.backupBytes,
    );
  }

  Future<void> removePlugin(String id) async {
    await _json(
      'DELETE',
      linkRoute('plugins', id),
      maximum: LinkLimits.backupBytes,
    );
  }

  Future<Map<String, Object?>> updateStatus() => _json('GET', 'update');
  Future<void> requestUpdate({required bool download}) async {
    await _json('POST', download ? 'update/download' : 'update/check');
  }

  Future<Map<String, Object?>> diagnostics({bool logs = false}) => _json(
    'GET',
    'diagnostics',
    query: {if (logs) 'logs': '1'},
    maximum: LinkLimits.diagnosticsBytes,
  );
  Future<Map<String, Object?>> backup({bool location = false}) => _json(
    'GET',
    'backup',
    query: {if (location) 'location': '1'},
    maximum: LinkLimits.backupBytes,
  );
  Future<LinkRestorePlan> previewRestore(Map<String, Object?> backup) async =>
      LinkRestorePlan.fromJson(
        await _json(
          'POST',
          'restore/preview',
          body: backup,
          maximum: LinkLimits.backupBytes,
        ),
      );
  Future<Map<String, Object?>> applyRestore(
    String planId,
    Map<String, Object?> backup,
  ) => _json(
    'POST',
    'restore',
    body: {'planId': planId, 'backup': backup},
    maximum: LinkLimits.backupBytes,
  );
}
