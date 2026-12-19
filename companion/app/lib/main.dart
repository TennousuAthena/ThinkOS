import 'package:flutter/material.dart';
import 'package:flutter/foundation.dart' show kIsWeb;

import 'web_home.dart' if (dart.library.io) 'home.dart';

void main() {
  runApp(const MainApp());
}

class MainApp extends StatelessWidget {
  const MainApp({super.key});

  @override
  Widget build(BuildContext context) {
    ThemeData theme(Brightness brightness) => ThemeData(
      colorScheme: ColorScheme.fromSeed(
        seedColor: const Color(0xff345b66),
        brightness: brightness,
      ),
      useMaterial3: true,
      fontFamily: kIsWeb ? 'CompanionWeb' : null,
    );
    return MaterialApp(
      title: 'ThinkOS 伙伴',
      debugShowCheckedModeBanner: false,
      theme: theme(Brightness.light),
      darkTheme: theme(Brightness.dark),
      home: const CompanionHome(),
    );
  }
}
