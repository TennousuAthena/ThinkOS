import 'dart:async';
import 'dart:typed_data';
import 'client.dart';
import 'endpoint.dart';
import 'link_models.dart';
import 'network_error_stub.dart' if (dart.library.io) 'network_error_io.dart';

typedef ReadChunk = Future<Uint8List> Function(int offset, int count);

final class LinkUpload {
  LinkUpload(
    this.request,
    this.read, {
    this.transferId,
    bool cancelling = false,
  }) : _cancel = cancelling;
  final LinkTransferRequest request;
  final ReadChunk read;
  String? transferId;
  int received = 0;
  String state = 'queued';
  Object? _failure;
  Object? get failure => _failure;
  String? get error => switch (_failure) {
    LinkProblem(:final code) => code,
    null => null,
    _ => 'source_unavailable',
  };
  int? get errorStatus => switch (_failure) {
    LinkProblem(:final status) => status,
    _ => null,
  };
  bool _cancel;
  bool get cancellationRequested => _cancel;
  final _result = Completer<LinkLibraryItem?>();
  Future<LinkLibraryItem?> get result => _result.future;
}

final class LinkUploadQueue {
  LinkUploadQueue(this.connect, this.changed);
  final Future<ThinkosLink> Function() connect;
  final FutureOr<void> Function(LinkUpload) changed;
  final List<LinkUpload> _pending = [];
  int _active = 0;

  void add(LinkUpload job) {
    _pending.add(job);
    _pump();
  }

  Future<void> cancel(LinkUpload job) async {
    if (job._result.isCompleted) return;
    job._cancel = true;
    if (job.transferId == null && _pending.remove(job)) {
      job.state = 'cancelled';
      await changed(job);
      job._result.complete(null);
    } else {
      job.state = 'cancelling';
      await changed(job);
    }
  }

  void _pump() {
    while (_active < 2 && _pending.isNotEmpty) {
      final job = _pending.removeAt(0);
      _active++;
      unawaited(
        _run(job).whenComplete(() {
          _active--;
          _pump();
        }),
      );
    }
  }

  Future<void> _run(LinkUpload job) async {
    ThinkosLink? peer;
    var delay = 300, chunkMax = LinkLimits.chunkBytes;
    try {
      while (true) {
        try {
          if (job._cancel && job.transferId == null) break;
          peer ??= await connect();
          if (job._cancel) {
            try {
              await peer.cancelTransfer(job.transferId!);
            } on LinkProblem catch (e) {
              if (e.status != 404) rethrow;
            }
            break;
          }
          if (job.transferId == null) {
            final reply = await peer.createTransfer(job.request);
            if (reply.item != null) {
              await _done(job, reply.item!);
              return;
            }
            final created = reply.transfer!;
            if (created.chunkMax < 1 ||
                created.chunkMax > LinkLimits.chunkBytes)
              throw const LinkProblem('bad_response');
            chunkMax = created.chunkMax;
            job.transferId = created.id;
            job.received = created.received;
            await changed(job);
          } else {
            final status = await peer.transferStatus(job.transferId!);
            if (status.size != job.request.size ||
                status.received > status.size)
              throw const LinkProblem('bad_response');
            job.received = status.received;
            if (status.state == 'error')
              throw const LinkProblem('commit_failed');
          }
          job.state = 'sending';
          await changed(job);
          while (job.received < job.request.size && !job._cancel) {
            final count = (job.request.size - job.received).clamp(1, chunkMax);
            final bytes = await job.read(job.received, count);
            if (bytes.length != count)
              throw const LinkProblem('source_changed');
            final next = await peer.putChunk(
              job.transferId!,
              job.received,
              job.request.size,
              bytes,
            );
            if (next != job.received + count)
              throw const LinkProblem('bad_response');
            job.received = next;
            delay = 300;
            await changed(job);
          }
          if (job._cancel) continue;
          job.state = 'committing';
          await changed(job);
          final item = await peer.finishTransfer(job.transferId!);
          await _done(job, item);
          return;
        } catch (error) {
          if (error is LinkProblem &&
              error.status == 404 &&
              job.transferId != null) {
            job.transferId = null;
            job.received = 0;
            await changed(job);
            continue;
          }
          if (error is LinkProblem &&
              !{
                'range_mismatch',
                'rate_limited',
                'too_many_transfers',
                'busy',
                'unavailable',
                'closed',
                'tls_failed',
              }.contains(error.code))
            rethrow;
          if (error is! LinkProblem &&
              error is! TimeoutException &&
              !connectivityError(error))
            rethrow;
          peer?.close();
          peer = null;
          job.state = 'waiting';
          await changed(job);
          final pause = error is LinkProblem
              ? error.retryAfterMs ?? delay
              : delay;
          await Future<void>.delayed(
            Duration(milliseconds: pause.clamp(100, 10000)),
          );
          delay = (delay * 2).clamp(300, 10000);
        }
      }
      job.state = 'cancelled';
      await changed(job);
      job._result.complete(null);
    } catch (error) {
      job._failure = error;
      job.state = 'error';
      await changed(job);
      job._result.completeError(error);
    } finally {
      peer?.close();
    }
  }

  Future<void> _done(LinkUpload job, LinkLibraryItem item) async {
    job.state = 'done';
    job.received = job.request.size;
    await changed(job);
    job._result.complete(item);
  }
}
