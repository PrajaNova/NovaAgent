import 'package:flutter/widgets.dart';

import '../theme/tokens.dart';
import 'svg_path.dart';

/// One line icon on a 24px grid: SVG path data, stroked at 1.8 (round caps
/// and joins), like the inline icons on the canvas (Lucide geometry).
@immutable
class NovaIconData {
  const NovaIconData(this.name, this.paths, {this.filled = false, this.stroke = 1.8});

  final String name;

  /// SVG path data on a 24x24 view box. Circles and rects are written as paths.
  final List<String> paths;

  /// Filled instead of stroked (only Stop).
  final bool filled;

  /// Stroke width in view-box units.
  final double stroke;

  static final Map<String, Path> _cache = {};

  Path get path => _cache.putIfAbsent(name, () {
        final p = Path();
        for (final d in paths) {
          p.addPath(parseSvgPath(d), Offset.zero);
        }
        return p;
      });
}

String _circle(double cx, double cy, double r) =>
    'M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0Z';

String _rect(double x, double y, double w, double h, [double rx = 0]) {
  if (rx == 0) return 'M$x ${y}h${w}v${h}h${-w}Z';
  return 'M${x + rx} ${y}h${w - 2 * rx}a$rx $rx 0 0 1 $rx ${rx}v${h - 2 * rx}'
      'a$rx $rx 0 0 1 ${-rx} ${rx}h${-(w - 2 * rx)}a$rx $rx 0 0 1 ${-rx} ${-rx}'
      'v${-(h - 2 * rx)}a$rx $rx 0 0 1 $rx ${-rx}Z';
}

/// The icon set. Names match what they show, not where they are used.
abstract final class NovaIcons {
  static final menu = NovaIconData('menu', const ['M4 8h16', 'M4 16h10']);
  static final plus = NovaIconData('plus', const ['M12 5v14', 'M5 12h14']);
  static final tools = NovaIconData('tools', const [
    'M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.8-3.8a6 6 0 0 1-7.9 7.9l-6.9 6.9a2.1 2.1 0 0 1-3-3l6.9-6.9a6 6 0 0 1 7.9-7.9z'
  ]);
  static final mic = NovaIconData('mic', [
    _rect(9, 2, 6, 12, 3),
    'M19 10a7 7 0 0 1-14 0',
    'M12 17v5',
  ]);
  static final micOff = NovaIconData('micOff', const [
    'M12 19v3',
    'M15 9.34V5a3 3 0 0 0-5.68-1.33',
    'M16.95 16.95A7 7 0 0 1 5 12v-2',
    'M18.89 13.23A7.05 7.05 0 0 0 19 12v-2',
    'M2 2l20 20',
    'M9 9v3a3 3 0 0 0 5.12 2.12',
  ]);

  /// Voice bars (Talk).
  static final talk = NovaIconData('talk',
      const ['M4 10v4', 'M8 7v10', 'M12 4v16', 'M16 7v10', 'M20 10v4']);
  static final send = NovaIconData('send', const [
    'M14.536 21.686a.5.5 0 0 0 .937-.024l6.5-19a.496.496 0 0 0-.635-.635l-19 6.5a.5.5 0 0 0-.024.937l7.93 3.18a2 2 0 0 1 1.112 1.11z',
    'm21.854 2.147-10.94 10.939',
  ]);
  static final arrowUp = NovaIconData('arrowUp', const ['M12 19V5', 'm5 12 7-7 7 7'], stroke: 2);
  static final stop = NovaIconData('stop', [_rect(5, 5, 14, 14, 3)], filled: true);
  static final check = NovaIconData('check', const ['M20 6 9 17l-5-5']);
  static final close = NovaIconData('close', const ['M18 6 6 18', 'M6 6l12 12']);
  static final chevronRight = NovaIconData('chevronRight', const ['m9 18 6-6-6-6']);
  static final chevronLeft = NovaIconData('chevronLeft', const ['m15 18-6-6 6-6']);
  static final chevronDown = NovaIconData('chevronDown', const ['m6 9 6 6 6-6']);
  static final back = NovaIconData('back', const ['m12 19-7-7 7-7', 'M19 12H5']);
  static final search = NovaIconData('search', [_circle(11, 11, 8), 'm21 21-4.3-4.3']);
  static final settings = NovaIconData('settings', [
    'M20 7h-9',
    'M14 17H5',
    _circle(17, 17, 3),
    _circle(7, 7, 3),
  ]);
  static final gear = NovaIconData('gear', const [
    'M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6Z',
    'M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 0 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 0 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 0 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 0 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1Z',
  ]);
  static final memory = NovaIconData('memory', const [
    'M12 5a3 3 0 1 0-5.9.8A4 4 0 0 0 4 12a4 4 0 0 0 2 6.5A3 3 0 0 0 12 19z',
    'M12 5a3 3 0 1 1 5.9.8A4 4 0 0 1 20 12a4 4 0 0 1-2 6.5A3 3 0 0 1 12 19z',
  ]);
  static final calendar = NovaIconData('calendar', [
    _rect(3, 4, 18, 18, 2),
    'M16 2v4M8 2v4M3 10h18',
  ]);

  /// Scheduled rules use the calendar.
  static final scheduled = calendar;
  static final activity = NovaIconData('activity',
      const ['M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01']);
  static final file = NovaIconData('file', const [
    'M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z',
    'M14 2v4a2 2 0 0 0 2 2h4',
  ]);
  static final image = NovaIconData('image', [
    _rect(3, 3, 18, 18, 2),
    _circle(9, 9, 2),
    'm21 15-3.086-3.086a2 2 0 0 0-2.828 0L6 21',
  ]);
  static final camera = NovaIconData('camera', [
    'M14.5 4h-5L7 7H4a2 2 0 0 0-2 2v9a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V9a2 2 0 0 0-2-2h-3l-2.5-3z',
    _circle(12, 13, 3),
  ]);
  static final trash = NovaIconData('trash',
      const ['M3 6h18', 'M8 6V4h8v2', 'M19 6l-1 14H6L5 6']);
  static final copy = NovaIconData('copy', [
    _rect(8, 8, 14, 14, 2),
    'M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2',
  ]);
  static final share = NovaIconData('share', const [
    'M4 12v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8',
    'M16 6l-4-4-4 4',
    'M12 2v13',
  ]);
  static final download = NovaIconData('download', const [
    'M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4',
    'M7 10l5 5 5-5',
    'M12 15V3',
  ]);

  /// A model (chip).
  static final model = NovaIconData('model', [
    _rect(4, 4, 16, 16, 2),
    _rect(9, 9, 6, 6, 1),
    'M15 2v2M15 20v2M2 15h2M2 9h2M20 15h2M20 9h2M9 2v2M9 20v2',
  ]);
  static final lock = NovaIconData('lock', [
    _rect(3, 11, 18, 11, 2),
    'M7 11V7a5 5 0 0 1 10 0v4',
  ]);
  static final shield = NovaIconData('shield', const [
    'M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z'
  ]);
  static final eye = NovaIconData('eye', [
    'M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0',
    _circle(12, 12, 3),
  ]);
  static final phone = NovaIconData('phone', [_rect(5, 2, 14, 20, 2), 'M12 18h.01']);
  static final bell = NovaIconData('bell', const [
    'M10.268 21a2 2 0 0 0 3.464 0',
    'M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326',
  ]);
  static final globe = NovaIconData('globe', [
    _circle(12, 12, 10),
    'M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20',
    'M2 12h20',
  ]);

  /// Skills (an open book).
  static final skills = NovaIconData('skills', const [
    'M12 7v14',
    'M3 18a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h5a4 4 0 0 1 4 4 4 4 0 0 1 4-4h5a1 1 0 0 1 1 1v13a1 1 0 0 1-1 1h-6a3 3 0 0 0-3 3 3 3 0 0 0-3-3z',
  ]);
  static final star = NovaIconData('star', const [
    'm12 3 2.6 5.6L20 9.3l-4 4.2 1 5.9-5-2.8-5 2.8 1-5.9-4-4.2 5.4-.7z',
  ]);
  static final more = NovaIconData('more',
      [_circle(12, 5, 1), _circle(12, 12, 1), _circle(12, 19, 1)]);

  /// Rename / new chat (pen).
  static final edit = NovaIconData('edit',
      const ['M12 20h9', 'M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z']);
  static final info = NovaIconData('info', [_circle(12, 12, 10), 'M12 16v-4', 'M12 8h.01']);
  static final warning = NovaIconData('warning', const [
    'M10.29 3.86 1.82 18a2 2 0 0 0 1.71 3h16.94a2 2 0 0 0 1.71-3L13.71 3.86a2 2 0 0 0-3.42 0z',
    'M12 9v4',
    'M12 17h.01',
  ]);
  static final clock = NovaIconData('clock', [_circle(12, 12, 10), 'M12 6v6l4 2']);
  static final link = NovaIconData('link', const [
    'M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71',
    'M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71',
  ]);
  static final speaker = NovaIconData('speaker', const [
    'M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z',
    'M16 9a5 5 0 0 1 0 6',
    'M19.364 18.364a9 9 0 0 0 0-12.728',
  ]);
  static final retry = NovaIconData('retry', const [
    'M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8',
    'M21 3v5h-5',
    'M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16',
    'M8 16H3v5',
  ]);
  static final person = NovaIconData('person',
      ['M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2', _circle(12, 7, 4)]);
  static final cloud = NovaIconData('cloud',
      const ['M17.5 19H9a7 7 0 1 1 6.71-9h1.79a4.5 4.5 0 1 1 0 9Z']);
  static final message = NovaIconData('message', const ['M7.9 20A9 9 0 1 0 4 16.1L2 22Z']);
  static final lightbulb = NovaIconData('lightbulb', const [
    'M9 18h6M10 22h4',
    'M12 2a7 7 0 0 0-4 12.7V16h8v-1.3A7 7 0 0 0 12 2z',
  ]);
  static final sparkle = NovaIconData('sparkle', const [
    'M12 3v4M12 17v4M3 12h4M17 12h4M5.6 5.6l2.8 2.8M15.6 15.6l2.8 2.8M5.6 18.4l2.8-2.8M15.6 8.4l2.8-2.8',
  ]);
  static final question = NovaIconData('question', [
    _circle(12, 12, 10),
    'M9.1 9a3 3 0 0 1 5.8 1c0 2-3 3-3 3',
    'M12 17h.01',
  ]);
  static final scale = NovaIconData('scale', const [
    'M12 3v18M5 21h14M6 7h12',
    'm6 7-3 7a3 3 0 0 0 6 0zM18 7l-3 7a3 3 0 0 0 6 0z',
  ]);

  /// Icon for a picked skill id; falls back to [star].
  static NovaIconData forSkill(String id) => switch (id) {
        'plan_my_day' => calendar,
        'rewrite' => edit,
        'draft_reply' => message,
        'summarize' => activity,
        'explain_simply' => lightbulb,
        'brainstorm' => sparkle,
        'quiz_me' => question,
        'decide' => scale,
        _ => star,
      };

  /// Every icon, for the gallery.
  static List<NovaIconData> get all => [
        menu, plus, tools, mic, micOff, talk, send, arrowUp, stop, check, close, //
        chevronRight, chevronLeft, chevronDown, back, search, settings, gear,
        memory, calendar, activity, file, image, camera, trash, copy, share,
        download, model, lock, shield, eye, phone, bell, globe, skills, star, more,
        edit, info, warning, clock, link, speaker, retry, person, cloud,
        message, lightbulb, sparkle, question, scale,
      ];
}

/// Draws a [NovaIconData] at [size] (20–22 in most places) in [color]
/// (default: the surrounding IconTheme colour, else Slate).
class NovaIcon extends StatelessWidget {
  const NovaIcon(this.icon,
      {super.key, this.size = 20, this.color, this.strokeWidth, this.semanticLabel});

  final NovaIconData icon;
  final double size;
  final Color? color;

  /// Stroke in view-box units; default the icon's own (1.8).
  final double? strokeWidth;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    final c = color ?? IconTheme.of(context).color ?? NovaColors.ink2;
    final paint = CustomPaint(
      size: Size.square(size),
      painter: _IconPainter(icon, c, strokeWidth ?? icon.stroke),
    );
    if (semanticLabel == null) return ExcludeSemantics(child: paint);
    return Semantics(label: semanticLabel, child: paint);
  }
}

class _IconPainter extends CustomPainter {
  _IconPainter(this.icon, this.color, this.stroke);
  final NovaIconData icon;
  final Color color;
  final double stroke;

  @override
  void paint(Canvas canvas, Size size) {
    final s = size.shortestSide / 24;
    canvas.save();
    canvas.scale(s);
    final paint = Paint()
      ..color = color
      ..isAntiAlias = true
      ..style = icon.filled ? PaintingStyle.fill : PaintingStyle.stroke
      ..strokeWidth = stroke
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round;
    canvas.drawPath(icon.path, paint);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_IconPainter old) =>
      old.icon != icon || old.color != color || old.stroke != stroke;
}
