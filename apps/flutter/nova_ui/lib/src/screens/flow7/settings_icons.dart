// The line icons of the phone Settings list, with the canvas geometry. Kept
// here (not in NovaIcons) because only this list uses these shapes.
import '../../icons/nova_icons.dart';

abstract final class SettingsIcons {
  static const model = NovaIconData('f7.model', [
    'M7 5h10a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2Z',
    'M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3',
  ]);
  static const voice = NovaIconData('f7.voice', [
    'M11 5 6 9H2v6h4l5 4z',
    'M15.5 8.5a5 5 0 0 1 0 7',
    'M19 5a10 10 0 0 1 0 14',
  ]);
  static const memory = NovaIconData('f7.memory', [
    'M12 5a3 3 0 1 0-5.9.8A4 4 0 0 0 4 12a4 4 0 0 0 2 6.5A3 3 0 0 0 12 19z',
    'M12 5a3 3 0 1 1 5.9.8A4 4 0 0 1 20 12a4 4 0 0 1-2 6.5A3 3 0 0 1 12 19z',
  ]);
  static const allowed = NovaIconData('f7.allowed', [
    'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z',
    'm9 12 2 2 4-4',
  ]);
  static const phone = NovaIconData('f7.phone', [
    'M8 2h8a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2Z',
    'M11 18h2',
  ]);
  static const bubble = NovaIconData('f7.bubble', [
    'M4 12a8 8 0 1 0 16 0a8 8 0 1 0-16 0Z',
    'M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0Z',
  ]);
  static const scheduled = NovaIconData('f7.scheduled', [
    'M5 4h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Z',
    'M16 2v4M8 2v4M3 10h18',
  ]);
  static const skills = NovaIconData('f7.skills', [
    'm12 3 2.6 5.6L20 9.3l-4 4.2 1 5.9-5-2.8-5 2.8 1-5.9-4-4.2 5.4-.7z',
  ]);
}
