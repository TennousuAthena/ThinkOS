import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';

String settingError(Object error, List<Map<String, Object?>> fields) {
  if (error is! LinkProblem || error.fields.isEmpty) return problem(error);
  const reasons = {
    'type': '类型有误',
    'range': '超出范围',
    'step': '不符合步长',
    'choice': '选项无效',
    'length': '文字过长',
    'format': '格式有误',
    'constraint': '与另一项冲突',
    'scope': '设置范围有误',
    'unknown': '未知设置',
    'module': '组件未就绪，请在 ThinkOS 设备上开启',
  };
  return error.fields
      .map((item) {
        final label =
            fields.where((f) => f['key'] == item.key).firstOrNull?['label'] ??
            item.key;
        return '$label · ${reasons[item.reason] ?? item.reason}';
      })
      .join('、');
}

Future<Object?> editSetting(
  BuildContext context,
  ThinkosLink peer,
  Map<String, Object?> field,
  String language,
) async {
  if (field['source'] == 'place') {
    return Navigator.push<LinkPlaceSelection>(
      context,
      MaterialPageRoute(builder: (_) => _PlaceEditor(peer, field, language)),
    );
  }
  final title = field['label'] as String;
  if (field['type'] == 'choice') {
    final source = field['source'];
    final options = source == 'timezone' || source == 'region'
        ? await peer.settingChoices(source as String, language: language)
        : [
            for (final row in (field['choices'] as List? ?? []))
              LinkSettingOption.fromJson(Map<String, Object?>.from(row as Map)),
          ];
    if (!context.mounted) return null;
    return Navigator.push<String>(
      context,
      MaterialPageRoute(
        builder: (_) => _Choices(
          title,
          options
              .where((o) => o.value.isNotEmpty || field['allowEmpty'] == true)
              .toList(),
          field['value'] as String,
        ),
      ),
    );
  }
  return showDialog<Object>(
    context: context,
    builder: (_) => _ValueEditor(field),
  );
}

class _Choices extends StatefulWidget {
  const _Choices(this.title, this.options, this.selected);
  final String title, selected;
  final List<LinkSettingOption> options;
  @override
  State<_Choices> createState() => _ChoicesState();
}

class _PlaceEditor extends StatefulWidget {
  const _PlaceEditor(this.peer, this.field, this.language);
  final ThinkosLink peer;
  final Map<String, Object?> field;
  final String language;
  @override
  State<_PlaceEditor> createState() => _PlaceEditorState();
}

class _PlaceEditorState extends State<_PlaceEditor> {
  final query = TextEditingController();
  final fields = <String, TextEditingController>{};
  late final Map place = widget.field['place'] as Map? ?? {};
  bool manual = false, busy = false;
  String? issue;
  LinkPlaceResults? result;
  late String zone = (place['timezone'] ?? '').toString();
  static const labels = {
    'name': '名称',
    'latitude': '纬度',
    'longitude': '经度',
    'elevation': '海拔',
  };
  @override
  void initState() {
    super.initState();
    for (final key in labels.keys) {
      fields[key] = TextEditingController(text: place[key]?.toString() ?? '');
    }
  }

  @override
  void dispose() {
    query.dispose();
    for (final text in fields.values) {
      text.dispose();
    }
    super.dispose();
  }

  Future<void> search() async {
    if (busy || query.text.trim().isEmpty) return;
    setState(() {
      busy = true;
      issue = null;
    });
    try {
      final found = await widget.peer.searchPlaces(
        query.text.trim(),
        language: widget.language,
      );
      if (mounted) setState(() => result = found);
    } catch (e) {
      if (mounted) {
        setState(
          () => issue = e is LinkProblem && e.status == 429
              ? '请稍后再搜索'
              : problem(e),
        );
      }
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> chooseZone() async {
    try {
      final options = await widget.peer.settingChoices(
        'timezone',
        language: widget.language,
      );
      if (!mounted) return;
      final chosen = await Navigator.push<String>(
        context,
        MaterialPageRoute(builder: (_) => _Choices('时区', options, zone)),
      );
      if (mounted && chosen != null) setState(() => zone = chosen);
    } catch (e) {
      if (mounted) setState(() => issue = problem(e));
    }
  }

  void save() {
    final latitude = double.tryParse(fields['latitude']!.text),
        longitude = double.tryParse(fields['longitude']!.text),
        height = fields['elevation']!.text.trim();
    final elevation = height.isEmpty ? 0.0 : double.tryParse(height);
    if (latitude == null ||
        !latitude.isFinite ||
        latitude.abs() > 90 ||
        longitude == null ||
        !longitude.isFinite ||
        longitude.abs() > 180 ||
        elevation == null ||
        !elevation.isFinite ||
        elevation < -500 ||
        elevation > 10000) {
      setState(() => issue = '地点数值无效');
      return;
    }
    Navigator.pop(
      context,
      LinkPlaceSelection(
        manual: {
          'name': fields['name']!.text.trim(),
          'latitude': latitude,
          'longitude': longitude,
          'elevation': elevation,
          'timezone': zone,
        },
      ),
    );
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: Text(widget.field['label'] as String),
      actions: [
        if (manual) TextButton(onPressed: save, child: const Text('保存')),
      ],
    ),
    body: ListView(
      padding: const EdgeInsets.all(16),
      children: [
        SegmentedButton<bool>(
          segments: const [
            ButtonSegment(value: false, label: Text('搜索')),
            ButtonSegment(value: true, label: Text('手填')),
          ],
          selected: {manual},
          onSelectionChanged: (value) => setState(() {
            manual = value.single;
            issue = null;
          }),
        ),
        if (issue != null) ListTile(title: Text(issue!)),
        if (manual) ...[
          for (final entry in labels.entries)
            TextField(
              controller: fields[entry.key],
              decoration: InputDecoration(
                labelText: entry.value,
                suffixText: entry.key == 'elevation' ? 'm' : null,
              ),
              keyboardType: entry.key == 'name'
                  ? TextInputType.text
                  : const TextInputType.numberWithOptions(
                      signed: true,
                      decimal: true,
                    ),
            ),
          ListTile(
            title: const Text('时区'),
            subtitle: Text(zone.isEmpty ? '跟随设备' : zone),
            onTap: chooseZone,
          ),
        ] else ...[
          TextField(
            controller: query,
            decoration: InputDecoration(
              labelText: '地点',
              suffixIcon: IconButton(
                tooltip: '搜索',
                icon: const Icon(Icons.search),
                onPressed: busy ? null : search,
              ),
            ),
            textInputAction: TextInputAction.search,
            onSubmitted: (_) => search(),
          ),
          if (busy) const LinearProgressIndicator(),
          if (result?.offline == true) const ListTile(title: Text('离线结果')),
          if (result != null && result!.items.isEmpty)
            const ListTile(title: Text('没有找到地点')),
          for (final item in result?.items ?? <LinkPlaceOption>[])
            ListTile(
              title: Text(item.name),
              subtitle: item.detail == null ? null : Text(item.detail!),
              onTap: () =>
                  Navigator.pop(context, LinkPlaceSelection(placeId: item.id)),
            ),
        ],
      ],
    ),
  );
}

class _ChoicesState extends State<_Choices> {
  String query = '';
  @override
  Widget build(BuildContext context) {
    final items = widget.options
        .where(
          (v) => ('${v.label} ${v.value} ${v.detail ?? ''}')
              .toLowerCase()
              .contains(query),
        )
        .toList();
    return Scaffold(
      appBar: AppBar(title: Text(widget.title)),
      body: Column(
        children: [
          if (widget.options.length > 12)
            Padding(
              padding: const EdgeInsets.all(12),
              child: TextField(
                decoration: const InputDecoration(
                  labelText: '搜索',
                  prefixIcon: Icon(Icons.search),
                ),
                onChanged: (v) =>
                    setState(() => query = v.trim().toLowerCase()),
              ),
            ),
          Expanded(
            child: ListView.builder(
              itemCount: items.length,
              itemBuilder: (_, index) {
                final item = items[index];
                return ListTile(
                  title: Text(item.label),
                  subtitle: item.detail?.isNotEmpty == true
                      ? Text(item.detail!)
                      : null,
                  trailing: item.value == widget.selected
                      ? const Icon(Icons.check)
                      : null,
                  onTap: () => Navigator.pop(context, item.value),
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

class _ValueEditor extends StatefulWidget {
  const _ValueEditor(this.field);
  final Map<String, Object?> field;
  @override
  State<_ValueEditor> createState() => _ValueEditorState();
}

class _ValueEditorState extends State<_ValueEditor> {
  late final text = TextEditingController(
    text: widget.field['secret'] == true
        ? ''
        : widget.field['value'].toString(),
  );
  late final clock = text.text.split(':');
  late int hour = int.parse(clock[0]), minute = int.parse(clock[1]);
  String? error;
  @override
  void dispose() {
    text.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final field = widget.field;
    final isNumber = field['type'] == 'number',
        isTime = field['type'] == 'time';
    final low = field['min'] as num?,
        high = field['max'] as num?,
        step = field['step'] as num?;
    DropdownButton<int> part(
      int value,
      Iterable<int> choices,
      ValueChanged<int> set,
    ) => DropdownButton<int>(
      value: value,
      items: [
        for (final i in choices)
          DropdownMenuItem(value: i, child: Text(i.toString().padLeft(2, '0'))),
      ],
      onChanged: (v) {
        if (v != null) setState(() => set(v));
      },
    );
    void save() {
      if (isTime) {
        Navigator.pop(
          context,
          '${hour.toString().padLeft(2, '0')}:${minute.toString().padLeft(2, '0')}',
        );
        return;
      }
      if (!isNumber) {
        final limit = field['maxLength'] as int?;
        if (limit != null && text.text.length > limit) {
          setState(() => error = '文字过长');
          return;
        }
        Navigator.pop(context, text.text);
        return;
      }
      final value = num.tryParse(text.text);
      if (value == null ||
          !value.isFinite ||
          (low != null && value < low) ||
          (high != null && value > high)) {
        setState(() => error = '数值超出范围');
        return;
      }
      final ticks = step == null ? 0 : (value - (low ?? 0)) / step;
      final presets = field['presets'] as List? ?? [];
      if ((ticks - ticks.round()).abs() > 0.000001 &&
          !presets.any((p) => p['value'] == value)) {
        setState(() => error = '不符合步长');
        return;
      }
      Navigator.pop(context, value);
    }

    void nudge(int direction) {
      final next =
          ((num.tryParse(text.text) ?? low ?? 0) + direction * (step ?? 1))
              .clamp(low ?? double.negativeInfinity, high ?? double.infinity);
      setState(() {
        text.text = num.parse(next.toStringAsFixed(8)).toString();
        error = null;
      });
    }

    return AlertDialog(
      title: Text(field['label'] as String),
      scrollable: true,
      content: isTime
          ? Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                part(hour, Iterable.generate(24), (v) => hour = v),
                const Text(':'),
                part(
                  minute,
                  Iterable.generate(12, (i) => i * 5),
                  (v) => minute = v,
                ),
              ],
            )
          : Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Row(
                  children: [
                    if (isNumber && step != null)
                      IconButton(
                        tooltip: '减少',
                        icon: const Icon(Icons.remove),
                        onPressed: () => nudge(-1),
                      ),
                    Expanded(
                      child: TextField(
                        controller: text,
                        autofocus: true,
                        obscureText: field['secret'] == true,
                        enableSuggestions: field['secret'] != true,
                        autocorrect: field['secret'] != true,
                        maxLength: field['maxLength'] as int?,
                        keyboardType: isNumber
                            ? const TextInputType.numberWithOptions(
                                decimal: true,
                                signed: true,
                              )
                            : TextInputType.text,
                        onSubmitted: (_) => save(),
                        decoration: InputDecoration(
                          hintText: field['placeholder'] as String?,
                          suffixText: field['unit'] as String?,
                          errorText: error,
                        ),
                      ),
                    ),
                    if (isNumber && step != null)
                      IconButton(
                        tooltip: '增加',
                        icon: const Icon(Icons.add),
                        onPressed: () => nudge(1),
                      ),
                  ],
                ),
                if (field['presets'] is List)
                  Wrap(
                    spacing: 8,
                    children: [
                      for (final preset in field['presets'] as List)
                        ActionChip(
                          label: Text(preset['label'].toString()),
                          onPressed: () => setState(
                            () => text.text = preset['value'].toString(),
                          ),
                        ),
                    ],
                  ),
              ],
            ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: const Text('取消'),
        ),
        FilledButton(onPressed: save, child: const Text('保存')),
      ],
    );
  }
}
