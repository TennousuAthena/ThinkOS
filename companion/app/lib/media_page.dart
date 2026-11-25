import 'dart:async';
import 'dart:io';

import 'package:desktop_drop/desktop_drop.dart';
import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:photo_manager/photo_manager.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'media_tasks.dart';

String formatBytes(int n) => n >= 1 << 30
    ? '${(n / (1 << 30)).toStringAsFixed(2)} GiB'
    : n >= 1 << 20
    ? '${(n / (1 << 20)).toStringAsFixed(1)} MiB'
    : n >= 1024
    ? '${(n / 1024).toStringAsFixed(0)} KiB'
    : '$n B';
const _roots = {'pictures': '照片', 'music': '音乐', 'movies': '视频'};

class MediaPage extends StatefulWidget {
  const MediaPage(
    this.devices,
    this.id, {
    super.key,
    this.chooseUploadFiles = openFiles,
    this.chooseSaveLocation = getSaveLocation,
  });
  final Devices devices;
  final String id;
  final Future<List<XFile>> Function() chooseUploadFiles;
  final Future<FileSaveLocation?> Function({String? suggestedName})
  chooseSaveLocation;
  @override
  State<MediaPage> createState() => _MediaPageState();
}

class _MediaPageState extends State<MediaPage> {
  late final uploads = widget.devices.uploads(widget.id);
  ThinkosLink? peer;
  StreamSubscription<LinkState>? states;
  StreamSubscription<Map<String, Object?>>? changes;
  String root = 'pictures', dir = '';
  String? cursor, issue;
  int generation = 0;
  List<String> dirs = [];
  List<LinkLibraryItem> items = [];
  List<LinkAlbumInfo> albums = [];
  LinkStorage? storage;
  bool busy = false;
  int cap = 100;
  @override
  void initState() {
    super.initState();
    unawaited(start());
  }

  @override
  void dispose() {
    states?.cancel();
    changes?.cancel();
    peer?.close();
    super.dispose();
  }

  Future<void> run(
    Future<void> Function() work, {
    String Function(Object) describe = problem,
  }) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await work();
    } catch (error) {
      if (mounted) {
        setState(() => issue = describe(error));
      }
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> start() async {
    await run(() async {
      await uploads.open();
      final client = await widget.devices.connect(
        widget.devices.saved[widget.id]!,
      );
      if (!mounted) {
        client.close();
        return;
      }
      peer = client;
      states = client.watch().listen(
        (_) {},
        onError: (Object e) {
          if (mounted) setState(() => issue = problem(e));
        },
      );
      changes = client.mediaChanges.listen((event) {
        if (event['type'] == 'album' ||
            (event['type'] == 'library' && event['root'] == root)) {
          unawaited(load(clearIssue: false));
        }
      });
      await load();
    });
  }

  Future<void> load({bool more = false, bool clearIssue = true}) async {
    final client = peer;
    if (client == null) return;
    final seq = ++generation;
    try {
      final page = await client.library(
        root,
        dir: dir,
        cursor: more ? cursor : null,
      );
      final space = await client.storageInfo();
      final currentAlbums = await client.albums();
      if (!mounted || generation != seq) return;
      setState(() {
        dirs = more ? [...dirs, ...page.dirs] : page.dirs;
        items = more ? [...items, ...page.items] : page.items;
        cursor = page.nextCursor;
        storage = space;
        albums = currentAlbums;
        if (clearIssue) issue = null;
      });
    } catch (e) {
      if (mounted && generation == seq) setState(() => issue = problem(e));
    }
  }

  String prefix(String a, String b) => a.isEmpty ? b : '$a/$b';
  Future<bool> confirmSize(int bytes) async {
    final client = peer;
    if (client == null) throw const LinkProblem('unavailable');
    final space = await client.storageInfo();
    final pending = uploads.jobs.keys.where(
      (job) => !{'done', 'cancelled', 'error'}.contains(job.state),
    );
    final available =
        (space.freeBytes -
                space.reserveBytes -
                pending.fold<int>(
                  0,
                  (total, job) => total + job.request.size - job.received,
                ))
            .clamp(0, space.freeBytes);
    if (bytes <= available) return true;
    if (!mounted) return false;
    return await showDialog<bool>(
          context: context,
          builder: (ctx) => AlertDialog(
            title: const Text('设备空间可能不足'),
            content: Text(
              '本次选择约 ${formatBytes(bytes)}，扣除预留和队列后约可用 ${formatBytes(available)}。重复文件可以跳过。',
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(ctx, false),
                child: const Text('取消'),
              ),
              TextButton(
                onPressed: () => Navigator.pop(ctx, true),
                child: const Text('继续检查'),
              ),
            ],
          ),
        ) ??
        false;
  }

  Future<void> chooseFiles() async {
    final files = await widget.chooseUploadFiles();
    if (files.isEmpty ||
        !await confirmSize(
          (await Future.wait(files.map((file) => file.length())))
              .fold<int>(0, (total, value) => total + value),
        )) {
      return;
    }
    for (final selected in files) {
      await uploads.send(File(selected.path));
    }
  }

  Future<void> sendPath(String path, {bool musicOnly = false}) async {
    if (await FileSystemEntity.isDirectory(path)) {
      final folder = Directory(path);
      final pending = <(File, String)>[];
      var bytes = 0;
      await for (final entry in folder.list(
        recursive: true,
        followLinks: false,
      )) {
        if (entry is! File) continue;
        final kind = mediaRoot(entry.path);
        if (kind == null || (musicOnly && kind != 'music')) continue;
        final relative = entry.path
            .substring(folder.path.length + 1)
            .replaceAll('\\', '/')
            .split('/');
        relative.removeLast();
        pending.add((entry, [fileName(path), ...relative].join('/')));
        bytes += await entry.length();
      }
      if (pending.isEmpty || !await confirmSize(bytes)) return;
      for (final (file, dir) in pending) {
        await uploads.send(file, dir: dir);
      }
    } else {
      final file = File(path);
      if (await confirmSize(await file.length())) await uploads.send(file);
    }
  }

  Future<void> chooseMusic() async {
    final path = await getDirectoryPath();
    if (path != null) await sendPath(path, musicOnly: true);
  }

  Future<void> sync(bool useAlbum) async {
    final client = peer;
    if (client == null) return;
    final sources = <File>[];
    late String source, name;
    if (useAlbum) {
      final permission = await PhotoManager.requestPermissionExtend(
        requestOption: const PermissionRequestOption(
          androidPermission: AndroidPermission(
            type: RequestType.image,
            mediaLocation: false,
          ),
        ),
      );
      if (!permission.hasAccess) throw const FormatException('需要读取所选相簿的权限。');
      final paths = await PhotoManager.getAssetPathList(
        type: RequestType.image,
      );
      if (!mounted) return;
      final chosen = await showDialog<AssetPathEntity>(
        context: context,
        builder: (ctx) => SimpleDialog(
          title: const Text('选择相簿'),
          children: [
            for (final path in paths)
              SimpleDialogOption(
                onPressed: () => Navigator.pop(ctx, path),
                child: Text(path.name),
              ),
          ],
        ),
      );
      if (chosen == null) return;
      source = 'album:${chosen.id}';
      name = chosen.name;
      for (final image in await chosen.getAssetListRange(start: 0, end: cap)) {
        final f = await image.originFile;
        if (f == null) throw const FormatException('有照片暂时无法读取，请稍后再同步。');
        sources.add(f);
      }
    } else {
      final path = await getDirectoryPath();
      if (path == null) return;
      source = 'folder:$path';
      name = fileName(path);
      final paths = <String>[];
      await for (final entity in Directory(
        path,
      ).list(recursive: true, followLinks: false)) {
        if (entity is File && mediaRoot(entity.path) == 'pictures') {
          paths.add(entity.path);
        }
      }
      paths.sort();
      sources.addAll(paths.take(cap).map(File.new));
    }
    await uploads.album(
      client,
      widget.devices.clientId,
      source,
      name,
      sources,
      cap,
      confirmSize: confirmSize,
    );
    await load();
  }

  Future<void> deleteItem(LinkLibraryItem item) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('从设备删除「${item.name}」？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('删除'),
          ),
        ],
      ),
    );
    if (ok == true) {
      await peer!.deleteFile(root, item.path);
      await load();
    }
  }

  Future<void> playItem(LinkLibraryItem item) {
    final index = items.indexOf(item);
    final offset = index ~/ 200 * 200;
    return peer!.playQueue(
      root,
      items.skip(offset).take(200).map((entry) => entry.path).toList(),
      start: index - offset + 1,
    );
  }

  Future<void> save(LinkLibraryItem item) async {
    final where = await widget.chooseSaveLocation(suggestedName: item.name);
    if (where == null) return;
    final temp = File('${where.path}.${newClientId()}.part');
    final output = await temp.open(mode: FileMode.write);
    try {
      try {
        for (
          var offset = 0;
          offset < item.size;
          offset += LinkLimits.chunkBytes
        ) {
          final count = (item.size - offset).clamp(1, LinkLimits.chunkBytes);
          await output.writeFrom(
            await peer!.readRange(root, item.path, offset, count),
          );
        }
        await output.flush();
      } finally {
        await output.close();
      }
      await temp.rename(where.path);
    } finally {
      if (await temp.exists()) await temp.delete();
    }
  }

  @override
  Widget build(BuildContext context) => DefaultTabController(
    length: 3,
    child: Scaffold(
      appBar: AppBar(
        title: const Text('设备文件'),
        bottom: const TabBar(
          tabs: [
            Tab(text: '媒体库'),
            Tab(text: '传输与相册'),
            Tab(text: '存储'),
          ],
        ),
      ),
      body: DropTarget(
        onDragDone: (event) => unawaited(
          run(() async {
            for (final file in event.files) {
              await sendPath(file.path);
            }
          }, describe: uploadProblem),
        ),
        child: Column(
          children: [
            if (busy) const LinearProgressIndicator(),
            if (issue != null)
              ListTile(
                title: Text(issue!),
                trailing: IconButton(
                  icon: const Icon(Icons.refresh),
                  onPressed: () => peer == null ? start() : load(),
                ),
              ),
            Expanded(
              child: TabBarView(
                children: [
                  ListView(
                    padding: const EdgeInsets.all(16),
                    children: [
                      Wrap(
                        spacing: 8,
                        children: [
                          for (final e in _roots.entries)
                            ChoiceChip(
                              label: Text(e.value),
                              selected: root == e.key,
                              onSelected: (_) {
                                setState(() {
                                  root = e.key;
                                  dir = '';
                                });
                                load();
                              },
                            ),
                        ],
                      ),
                      if (dir.isNotEmpty)
                        ListTile(
                          leading: const Icon(Icons.arrow_upward),
                          title: Text(dir),
                          onTap: () {
                            dir = dir.contains('/')
                                ? dir.substring(0, dir.lastIndexOf('/'))
                                : '';
                            load();
                          },
                        ),
                      for (final name in dirs)
                        ListTile(
                          leading: const Icon(Icons.folder_outlined),
                          title: Text(name),
                          onTap: () {
                            dir = prefix(dir, name);
                            load();
                          },
                        ),
                      for (final item in items)
                        ListTile(
                          title: Text(item.name),
                          subtitle: Text(formatBytes(item.size)),
                          leading: Icon(
                            item.kind == 'image'
                                ? Icons.image_outlined
                                : item.kind == 'audio'
                                ? Icons.music_note
                                : Icons.movie_outlined,
                          ),
                          onTap: item.kind == 'image'
                              ? null
                              : () => run(() => playItem(item)),
                          trailing: PopupMenuButton<String>(
                            onSelected: (v) => run(
                              () => v == 'save' ? save(item) : deleteItem(item),
                              describe: (error) =>
                                  problem(error, deletingFile: v == 'delete'),
                            ),
                            itemBuilder: (_) => const [
                              PopupMenuItem(value: 'save', child: Text('取回文件')),
                              PopupMenuItem(
                                value: 'delete',
                                child: Text('从设备删除'),
                              ),
                            ],
                          ),
                        ),
                      if (cursor != null)
                        TextButton(
                          onPressed: () => load(more: true),
                          child: const Text('更多'),
                        ),
                      if (dirs.isEmpty && items.isEmpty && peer != null)
                        const ListTile(title: Text('这个目录还没有媒体')),
                    ],
                  ),
                  ListView(
                    padding: const EdgeInsets.all(16),
                    children: [
                      Wrap(
                        spacing: 8,
                        children: [
                          FilledButton.icon(
                            onPressed: busy
                                ? null
                                : () =>
                                      run(chooseFiles, describe: uploadProblem),
                            icon: const Icon(Icons.upload_file),
                            label: const Text('发送文件'),
                          ),
                          OutlinedButton(
                            onPressed: busy
                                ? null
                                : () =>
                                      run(chooseMusic, describe: uploadProblem),
                            child: const Text('发送音乐文件夹'),
                          ),
                        ],
                      ),
                      if (Platform.isMacOS ||
                          Platform.isWindows ||
                          Platform.isLinux)
                        const Padding(
                          padding: EdgeInsets.symmetric(vertical: 8),
                          child: Text('也可以把文件或文件夹拖进这个窗口。'),
                        ),
                      const Divider(),
                      ListTile(
                        title: const Text('相册张数上限'),
                        trailing: DropdownButton<int>(
                          value: cap,
                          items: [
                            for (final n in [10, 25, 50, 100, 200, 300])
                              DropdownMenuItem(value: n, child: Text('$n')),
                          ],
                          onChanged: (n) => setState(() => cap = n ?? cap),
                        ),
                      ),
                      Wrap(
                        spacing: 8,
                        children: [
                          OutlinedButton(
                            onPressed: busy
                                ? null
                                : () => run(
                                    () => sync(false),
                                    describe: uploadProblem,
                                  ),
                            child: const Text('同步照片文件夹'),
                          ),
                          if (Platform.isAndroid ||
                              Platform.isIOS ||
                              Platform.isMacOS)
                            OutlinedButton(
                              onPressed: busy
                                  ? null
                                  : () => run(
                                      () => sync(true),
                                      describe: uploadProblem,
                                    ),
                              child: const Text('同步系统相簿'),
                            ),
                        ],
                      ),
                      for (final a in albums)
                        ListTile(
                          leading: const Icon(Icons.photo_album_outlined),
                          title: Text(a.name),
                          subtitle: Text(
                            '${a.count} 张 · ${formatBytes(a.bytes)}',
                          ),
                        ),
                      const Divider(),
                      ListenableBuilder(
                        listenable: uploads,
                        builder: (_, _) => Column(
                          children: [
                            for (final job
                                in uploads.jobs.keys.toList().reversed)
                              ListTile(
                                title: Text(job.request.name),
                                subtitle: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Text(
                                      job.failure != null
                                          ? uploadProblem(job.failure!)
                                          : ({
                                                  'queued': '排队中',
                                                  'sending': '发送中',
                                                  'waiting': '等待重试',
                                                  'committing': '正在入库',
                                                  'done': '已完成',
                                                  'cancelled': '已取消',
                                                  'cancelling': '正在取消',
                                                }[job.state] ??
                                                job.state),
                                    ),
                                    if (job.state == 'sending')
                                      LinearProgressIndicator(
                                        value: job.received / job.request.size,
                                      ),
                                  ],
                                ),
                                trailing:
                                    {
                                      'queued',
                                      'sending',
                                      'waiting',
                                    }.contains(job.state)
                                    ? IconButton(
                                        tooltip: '取消传输',
                                        icon: const Icon(Icons.close),
                                        onPressed: () =>
                                            uploads.queue.cancel(job),
                                      )
                                    : null,
                              ),
                          ],
                        ),
                      ),
                    ],
                  ),
                  ListView(
                    padding: const EdgeInsets.all(16),
                    children: [
                      if (storage case final space?) ...[
                        ListTile(
                          title: const Text('可用空间'),
                          trailing: Text(formatBytes(space.freeBytes)),
                        ),
                        ListTile(
                          title: const Text('保留空间'),
                          trailing: Text(formatBytes(space.reserveBytes)),
                        ),
                        for (final entry in {
                          '照片': space.roots.pictures,
                          '音乐': space.roots.music,
                          '视频': space.roots.movies,
                        }.entries)
                          ListTile(
                            title: Text(entry.key),
                            subtitle: Text(
                              entry.value == null
                                  ? '正在统计'
                                  : '${entry.value!.files} 个文件',
                            ),
                            trailing: Text(
                              entry.value == null
                                  ? ''
                                  : formatBytes(entry.value!.bytes),
                            ),
                          ),
                      ],
                      TextButton(
                        onPressed: () => load(),
                        child: const Text('刷新'),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    ),
  );
}
