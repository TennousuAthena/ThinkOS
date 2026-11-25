part of 'client.dart';

extension LinkFiles on ThinkosLink {
  Future<({int status, Object? data})> _fileRequest(
    String method,
    String route, {
    Map<String, Object?>? body,
    Uint8List? bytes,
    String? range,
    Map<String, String>? query,
  }) async {
    if (token == null) throw const LinkProblem('unauthorized');
    final response = await transport.request(
      method,
      route,
      token: token,
      body: body,
      binary: bytes,
      contentRange: range,
      query: query,
      timeout: const Duration(seconds: 60),
    );
    if (response.status == 204) return (status: 204, data: null);
    final value = jsonDecode(utf8.decode(response.bytes));
    if (response.status < 200 || response.status >= 300) {
      final err = LinkFailure.fromJson(value as Map<String, Object?>).error;
      throw LinkProblem(
        err.code,
        status: response.status,
        retryAfterMs: err.retryAfterMs,
        received: err.received,
      );
    }
    return (status: response.status, data: value);
  }

  Future<({LinkTransferCreated? transfer, LinkLibraryItem? item})>
  createTransfer(LinkTransferRequest request) async {
    final result = await _fileRequest(
      'POST',
      'transfers',
      body: request.toJson(),
    );
    final data = result.data as Map<String, Object?>;
    return switch (result.status) {
      201 => (transfer: LinkTransferCreated.fromJson(data), item: null),
      200 => (transfer: null, item: LinkTransferDone.fromJson(data).item),
      _ => throw const LinkProblem('bad_response'),
    };
  }

  Future<LinkTransferStatus> transferStatus(String id) async {
    final result = await _fileRequest('GET', 'transfers/$id');
    return LinkTransferStatus.fromJson(result.data as Map<String, Object?>);
  }

  Future<int> putChunk(String id, int start, int size, Uint8List bytes) async {
    if (bytes.isEmpty ||
        bytes.length > LinkLimits.chunkBytes ||
        start < 0 ||
        start + bytes.length > size)
      throw const LinkProblem('range_mismatch');
    final result = await _fileRequest(
      'PUT',
      'transfers/$id',
      bytes: bytes,
      range: 'bytes $start-${start + bytes.length - 1}/$size',
    );
    return LinkTransferOffset.fromJson(
      result.data as Map<String, Object?>,
    ).received;
  }

  Future<LinkLibraryItem> finishTransfer(String id) async {
    while (true) {
      final result = await _fileRequest(
        'POST',
        'transfers/$id/commit',
        body: {},
      );
      if (result.status == 200)
        return LinkCommitted.fromJson(result.data as Map<String, Object?>).item;
      if (result.status != 202) throw const LinkProblem('bad_response');
      var state = 'committing';
      while (state == 'committing') {
        await Future<void>.delayed(const Duration(milliseconds: 400));
        final status = await _fileRequest('GET', 'transfers/$id');
        final data = status.data as Map<String, Object?>;
        state = LinkTransferStatus.fromJson(data).state;
        if (state == 'error')
          throw LinkProblem(data['error'] as String? ?? 'unavailable');
      }
      if (state != 'done' && state != 'receiving')
        throw const LinkProblem('bad_response');
    }
  }

  Future<void> cancelTransfer(String id) async {
    await _fileRequest('DELETE', 'transfers/$id');
  }

  Future<LinkStorage> storageInfo() async => LinkStorage.fromJson(
    (await _fileRequest('GET', 'storage')).data as Map<String, Object?>,
  );
  Future<LinkLibraryPage> library(
    String root, {
    String dir = '',
    String? cursor,
    int limit = 100,
  }) async => LinkLibraryPage.fromJson(
    (await _fileRequest(
          'GET',
          'library/$root',
          query: {
            'dir': dir,
            'limit': '$limit',
            if (cursor != null) 'cursor': cursor,
          },
        )).data
        as Map<String, Object?>,
  );
  Future<void> deleteFile(String root, String path) async {
    await _fileRequest('DELETE', 'library/$root/file', query: {'path': path});
  }

  Future<Uint8List> readRange(
    String root,
    String path,
    int start,
    int length,
  ) async {
    if (token == null) throw const LinkProblem('unauthorized');
    if (length < 1 || length > LinkLimits.chunkBytes || start < 0)
      throw const LinkProblem('range_mismatch');
    final result = await transport.request(
      'GET',
      'library/$root/file',
      token: token,
      query: {'path': path},
      range: 'bytes=$start-${start + length - 1}',
      maximum: length,
    );
    if (result.status != 206 || result.bytes.length != length)
      throw LinkProblem('range_mismatch', status: result.status);
    return result.bytes;
  }

  Future<List<LinkAlbumInfo>> albums() async =>
      ((await _fileRequest('GET', 'albums')).data as List)
          .map((entry) => LinkAlbumInfo.fromJson(entry as Map<String, Object?>))
          .toList();
  Future<LinkAlbumMissing> syncAlbum(String id, LinkAlbumUpdate update) async =>
      LinkAlbumMissing.fromJson(
        (await _fileRequest('PUT', 'albums/$id', body: update.toJson())).data
            as Map<String, Object?>,
      );
  Future<void> deleteAlbum(String id) async {
    await _fileRequest('DELETE', 'albums/$id');
  }

  Future<void> playQueue(String root, List<String> paths, {int start = 1}) =>
      command('media.queue', {
        'items': [
          for (final path in paths) {'root': root, 'path': path},
        ],
        'start': start,
      });
}
