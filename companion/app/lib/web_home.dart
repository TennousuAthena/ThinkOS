import 'package:flutter/material.dart';

class CompanionHome extends StatelessWidget {
  const CompanionHome({super.key});

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('ThinkOS 伙伴')),
    body: const SafeArea(
      child: Center(
        child: Padding(
          padding: EdgeInsets.all(32),
          child: Text(
            '请在手机或电脑上的 ThinkOS 伙伴中配对和遥控设备。',
            textAlign: TextAlign.center,
          ),
        ),
      ),
    ),
  );
}
