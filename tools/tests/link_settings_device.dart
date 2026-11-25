import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:thinkos_link/thinkos_link.dart';

Future<void> main(List<String> args) async {
  final input = StreamIterator(stdin.transform(utf8.decoder).transform(const LineSplitter()));
  Future<String> local(String action) async {
    stdout.writeln('LOCAL ' + action);
    if (!await input.moveNext().timeout(const Duration(minutes: 2))) throw StateError('USB driver closed');
    return input.current;
  }
  void check(bool value, String label) { if (!value) throw StateError(label); }
  final peers = <ThinkosLink>[];
  Future<ThinkosLink> pair() async {
    final qr = LinkQr.parse(await local('qr'));
    final peer = ThinkosLink(qr.addresses.first, expectedFingerprint: qr.fingerprint);
    await peer.hello(expectedId: qr.deviceId);
    await peer.pairQr(qr, newClientId(), '设置验收', 'macos');
    peers.add(peer); return peer;
  }
  StreamSubscription<LinkState>? states;
  try {
    final owner=await pair(), other=await pair();
    final liveIds=(await owner.clients()).where((c)=>c.self).map((c)=>c.clientId).toSet()..addAll((await other.clients()).where((c)=>c.self).map((c)=>c.clientId));
    for(final item in await owner.clients()){
      if(item.name=='设置验收' && item.platform=='macos' && !liveIds.contains(item.clientId))await owner.remove(item.clientId);
    }
    final ready=Completer<void>(); states=owner.watch().listen((_) { if(!ready.isCompleted) ready.complete(); },onError:(Object error) {if(!ready.isCompleted)ready.completeError(error);});
    await ready.future.timeout(const Duration(seconds:12));
    final scopes=await owner.settingsScopes(language:'zh-Hans');
    final counts=<String,int>{};
    for(final scope in scopes){ final page=await owner.settingsPage(scope.scope,language:'zh-Hans'); counts[scope.scope]=page.fields.length; }
    Future<LinkSettingsPage> system()=>owner.settingsPage('system',language:'zh-Hans');
    var page=await system();
    final english=await owner.settingsPage('system',language:'en');
    check(page.fields.first['label']!=english.fields.first['label'],'localized labels');
    check(page.fields.where((f)=>f['source']=='place').every((f)=>!f.containsKey('searchUrl')),'private search endpoint');
    if(args.contains('--readonly')){
      await File(args.first+'/device-descriptions.json').writeAsString(const JsonEncoder.withIndent('  ').convert({'scopes':counts,'languages':['zh-Hans','en'],'redactedSearchUrl':true}));
      stdout.writeln('PASS installed scopes, bilingual labels and hidden endpoint redaction');return;
    }
    final zoneBefore=await local('androidZone');
    final option=page.fields.firstWhere((f)=>f['key']=='units.system');
    final unit=option['value']=='metric'?'imperial':'metric';
    final event=owner.settingsChanges.firstWhere((e)=>e.scope=='system').timeout(const Duration(seconds:8));
    final changed=await owner.changeSettings('system',page.rev,{'units.system':unit});
    check((await event).rev==changed.rev,'settings event');
    try {await other.changeSettings('system',page.rev,{'units.system':unit}); throw StateError('stale edit accepted');}
    on LinkProblem catch(e){check(e.status==412 && e.rev==changed.rev,'412 and rev');}
    for(final key in ['link.enabled','link.port','location.mode']) {
      try { await owner.changeSettings('system',changed.rev,{key:0}); throw StateError('protected field accepted'); }
      on LinkProblem catch(e){check(e.status==(key=='location.mode'?404:403),'protected '+key);}
    }
    try {await owner.changeSettings('system',changed.rev,{'sleep.start':'07:05','sleep.end':'07:05'}); throw StateError('constraint accepted');}
    on LinkProblem catch(e){check(e.status==400 && e.fields.map((x)=>x.key).toSet().containsAll(['sleep.start','sleep.end']),'paired constraint');}
    if(changed.fields.any((f)=>f['key']=='cast.miracast' && f['value']==false)) {
      final original=changed.fields.firstWhere((f)=>f['key']=='cast.miracast');
      try {final enabled=await owner.changeSettings('system',changed.rev,{'cast.miracast':true});
        if(original['overridden']==true){await owner.changeSettings('system',enabled.rev,{'cast.miracast':false});}
        else {await owner.resetSettings('system',enabled.rev,keys:['cast.miracast']);}}
      on LinkProblem catch(e){check(e.status==503 && e.fields.single.reason=='module','Miracast module');}
    }
    final regions=await owner.settingChoices('region',language:'zh-Hans'),zones=await owner.settingChoices('timezone',language:'zh-Hans');
    check(regions.any((o)=>o.value=='HK') && zones.any((o)=>o.value=='Asia/Hong_Kong'),'native selector inventory');
    stdout.writeln('PASS protected fields, concurrent revisions, events, native choices');
    final port=int.parse(await local('offlineSearch ' + owner.address.port.toString()));
    final usb=ThinkosLink(LinkAddress('127.0.0.1',port),expectedFingerprint:owner.fingerprint,token:owner.token);
    late LinkPlaceResults offline;
    try {await usb.hello(); offline=await usb.searchPlaces('Shanghai',language:'en');}
    finally {usb.close();await local('restoreWifi');}
    final reconnect=Stopwatch()..start();
    while(true){try{await owner.hello();break;}on IOException{if(reconnect.elapsed.inSeconds>45)rethrow;}on TimeoutException{if(reconnect.elapsed.inSeconds>45)rethrow;} await Future<void>.delayed(const Duration(milliseconds:500));}
    check(offline.offline && offline.items.isNotEmpty,'offline search');
    stdout.writeln('PASS real offline search and restored LAN');
    final place=Map<String,Object?>.from(page.fields.singleWhere((f)=>f['key']=='location.name')['place'] as Map);
    final manual=LinkPlaceSelection(manual:{for(final key in ['name','latitude','longitude','elevation','timezone'])key:place[key]});
    await owner.selectPlace((await system()).rev,LinkPlaceSelection(placeId:offline.items.first.id));
    await owner.selectPlace((await system()).rev,manual);
    page=await system(); final field=page.fields.firstWhere((f)=>f['key']=='location.name');
    check((field['place'] as Map)['timezone']==place['timezone'] && await local('androidZone')==zoneBefore,'ThinkOS and Android zones');
    final section=page.sections!.firstWhere((s)=>s['id']==field['section'])['label'];
    await owner.resetSettings('system',page.rev,keys:['location.name']);
    check(await local('androidZone')==zoneBefore,'Android zone after reset');
    await owner.selectPlace((await system()).rev,manual);
    await local('nativePlace '+jsonEncode([section,place['name']]));
    await File(args.first+'/device-settings.json').writeAsString(const JsonEncoder.withIndent('  ').convert({'scopes':counts,'localized':true,'conflict':412,'constraints':2,'settingsEvent':true,'regions':regions.length,'timezones':zones.length,'offlineResults':offline.items.length,'sameAndroidZone':true}));
    stdout.writeln('PASS native descriptions, device-only and hidden fields, conflict, constraints, events, choices and location');
  } catch(e){stdout.writeln('FAILED settings exercise: ' + e.runtimeType.toString() + (e is LinkProblem?' '+e.code:''));rethrow;}
  finally {
    for(final peer in peers.reversed){
      peer.close(); final end=Stopwatch()..start();
      while(true){final fresh=ThinkosLink(peer.address,expectedFingerprint:peer.fingerprint,token:peer.token);
        try {await fresh.hello();await fresh.remove('self');break;}
        on LinkProblem catch(e){if(e.status==401||e.status==404)break;rethrow;}
        on IOException{if(end.elapsed.inSeconds>45)rethrow;}
        on TimeoutException{if(end.elapsed.inSeconds>45)rethrow;}
        finally{fresh.close();} await Future<void>.delayed(const Duration(milliseconds:500));}
    }
    await states?.cancel();
    await input.cancel();
  }
}
