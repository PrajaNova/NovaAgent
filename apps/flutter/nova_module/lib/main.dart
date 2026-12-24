// The Flutter module embedded in the NovaAgent Android app: the whole UI,
// talking to the native host over the `nova/host` channels.
import 'package:flutter/widgets.dart';
import 'package:nova_ui/nova_ui.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(NovaApp(host: ChannelNovaHost()));
}
