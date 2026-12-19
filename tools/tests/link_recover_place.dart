import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:thinkos_link/thinkos_link.dart';

Future<void> main(List<String> args) async {
  final output = Directory(args.single);
  final input = StreamIterator(stdin.transform(utf8.decoder).transform(const LineSplitter()));
  stdout.writeln('LOCAL qr');
  if (!await input.moveNext()) throw StateError('Missing local pairing response');
  final qr = LinkQr.parse(input.current);
  final peer = ThinkosLink(qr.addresses.first, expectedFingerprint:qr.fingerprint);
  Future<LinkSettingsPage> system() => peer.settingsPage('system',language:'zh-Hans');
  Future<void> record(String name,Object value) => File(output.path+'/'+name+'.json').writeAsString(const JsonEncoder.withIndent('  ').convert(value));
  try {
    await peer.hello(expectedId:qr.deviceId);
    await peer.pairQr(qr,newClientId(),'地点恢复','macos');
    LinkPlaceOption? selected;
    try {
      final result=await peer.searchPlaces('阜新市',language:'zh-Hans');
      await record('search',result.toJson());
      selected=result.items.where((row)=>row.name=='阜新市' && row.detail?.contains('辽宁')==true && row.detail?.contains('中国')==true).firstOrNull;
    } catch(error) {
      await record('search-failure',{'error':error is LinkProblem?error.code:error.runtimeType.toString()});
    }
    final revision=(await system()).rev;
    if(selected==null){
      await peer.resetSettings('system',revision,keys:['location.name']);
    }else{
      await peer.selectPlace(revision,LinkPlaceSelection(placeId:selected.id));
    }
    final field=(await system()).fields.singleWhere((f)=>f['key']=='location.name');
    await record('selection',{'mode':selected==null?'device-default':'native-search','place':field['place']});
    stdout.writeln(selected==null?'PASS approved fallback to the device location default':'PASS Fuxin, Liaoning selected from device search');
  } finally {
    try {if(peer.token!=null)await peer.remove('self');}finally{peer.close();await input.cancel();}
  }
}
