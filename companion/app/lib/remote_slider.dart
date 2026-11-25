import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';

enum RemoteSetting {
  brightness('亮度', 'display.brightness', 'level'),
  position('进度', 'media.seek', 'positionMs'),
  volume('音量', 'media.volume', 'level');

  const RemoteSetting(this.label, this.command, this.argument);
  final String label, command, argument;
}

typedef _Reading = ({int value, int maximum, bool playing});

class RemoteSlider extends StatefulWidget {
  const RemoteSlider(
    this.setting,
    this.snapshot,
    this.peer, {
    super.key,
    required this.editable,
  });
  final bool editable;
  final RemoteSetting setting;
  final ValueListenable<LinkState> snapshot;
  final ThinkosLink? peer;

  @override
  State<RemoteSlider> createState() => _RemoteSliderState();
}

class _RemoteSliderState extends State<RemoteSlider> {
  late _Reading reading;
  double? dragging;
  int? pending;
  String? error;
  int request = 0;
  Timer? readbackTimer, ticker;
  int elapsedSeconds = 0;

  _Reading read() {
    final state = widget.snapshot.value;
    return switch (widget.setting) {
      RemoteSetting.volume => (
        value: state.volume.level,
        maximum: 100,
        playing: false,
      ),
      RemoteSetting.brightness => (
        value: state.brightness.level,
        maximum: 100,
        playing: false,
      ),
      RemoteSetting.position => (
        value: state.media?.positionMs ?? 0,
        maximum: state.media?.durationMs ?? 0,
        playing: state.media?.state == 'playing',
      ),
    };
  }

  @override
  void initState() {
    super.initState();
    widget.snapshot.addListener(receive);
    reading = read();
    startClock();
  }

  @override
  void didUpdateWidget(RemoteSlider old) {
    super.didUpdateWidget(old);
    if (old.snapshot != widget.snapshot) {
      old.snapshot.removeListener(receive);
      widget.snapshot.addListener(receive);
    }
    if (old.peer != widget.peer ||
        old.snapshot != widget.snapshot ||
        old.setting != widget.setting) {
      cancelRequest();
      dragging = null;
      error = null;
      reading = read();
      startClock();
    }
  }

  @override
  void dispose() {
    widget.snapshot.removeListener(receive);
    readbackTimer?.cancel();
    ticker?.cancel();
    super.dispose();
  }

  int get projected =>
      (reading.value + elapsedSeconds * 1000).clamp(0, reading.maximum);

  void startClock() {
    ticker?.cancel();
    elapsedSeconds = 0;
    if (!reading.playing ||
        widget.peer == null ||
        projected == reading.maximum) {
      return;
    }
    ticker = Timer.periodic(const Duration(seconds: 1), (timer) {
      elapsedSeconds = timer.tick;
      if (projected == reading.maximum) timer.cancel();
      if (dragging == null && pending == null) setState(() {});
    });
  }

  void receive() {
    if (readbackTimer != null) {
      resumeFromDevice();
      return;
    }
    if (dragging != null || pending != null) return;
    final next = read();
    if (reading == next) return;
    reading = next;
    startClock();
    setState(() {});
  }

  void resumeFromDevice([String? failure]) {
    setState(() {
      cancelRequest();
      reading = read();
      startClock();
      error = failure;
    });
  }

  void cancelRequest() {
    request++;
    readbackTimer?.cancel();
    readbackTimer = null;
    pending = null;
  }

  void drag(double value) {
    if (dragging == null) cancelRequest();
    setState(() {
      error = null;
      dragging = value;
    });
  }

  Future<void> commit(double value) async {
    final peer = widget.peer;
    if (peer == null) return;
    final target = value.round();
    cancelRequest();
    final serial = request;
    setState(() {
      dragging = null;
      pending = target;
      error = null;
    });
    try {
      await peer.command(widget.setting.command, {
        widget.setting.argument: target,
      });
    } catch (cause) {
      if (mounted && serial == request) resumeFromDevice(problem(cause));
      return;
    }
    if (!mounted || serial != request) return;
    readbackTimer = Timer(const Duration(milliseconds: 1500), resumeFromDevice);
  }

  String time(int ms) =>
      '${ms ~/ 60000}:${(ms ~/ 1000 % 60).toString().padLeft(2, '0')}';

  @override
  Widget build(BuildContext context) {
    final value = (dragging ?? pending?.toDouble() ?? projected.toDouble())
        .clamp(0.0, reading.maximum.toDouble());
    final displayed = widget.setting == RemoteSetting.position
        ? '${time(value.round())} / ${time(reading.maximum)}'
        : '${value.round()}%';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text(widget.setting.label, style: const TextStyle(fontSize: 14)),
            Text(
              displayed,
              style: const TextStyle(
                fontSize: 14,
                fontFeatures: [FontFeature.tabularFigures()],
              ),
            ),
          ],
        ),
        Semantics(
          label: widget.setting.label,
          child: Slider(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 14),
            value: value,
            max: reading.maximum > 0 ? reading.maximum.toDouble() : 1,
            semanticFormatterCallback: (value) =>
                widget.setting == RemoteSetting.position
                ? time(value.round())
                : '${value.round()}%',
            onChanged: widget.peer == null || !widget.editable ? null : drag,
            onChangeEnd: widget.peer == null || !widget.editable
                ? null
                : commit,
          ),
        ),
        if (error != null)
          Semantics(
            liveRegion: true,
            child: Text(
              error!,
              style: TextStyle(
                fontSize: 14,
                color: Theme.of(context).colorScheme.error,
              ),
            ),
          ),
      ],
    );
  }
}
