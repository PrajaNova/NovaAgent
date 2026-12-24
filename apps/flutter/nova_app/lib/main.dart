// NovaAgent: one Flutter app for Android, iOS and macOS. With
// `--dart-define=FAKE_HOST=true` it runs on FakeHost's example data;
// otherwise it talks to the native host over the `nova/host` channels.
import 'package:flutter/widgets.dart';
import 'package:nova_ui/nova_ui.dart';

const _fakeHost = bool.fromEnvironment('FAKE_HOST');
const _initialRoute = String.fromEnvironment('ROUTE');

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final NovaHost host = _fakeHost ? FakeHost() : ChannelNovaHost();
  runApp(NovaApp(host: host, initialRoute: _initialRoute.isEmpty ? null : _initialRoute));
}
