import 'dart:ui';

/// Parses SVG path data (`d`) into a [Path]. Supports M L H V C S Q T A Z in
/// absolute and relative forms, which covers every icon on the canvas.
Path parseSvgPath(String d) {
  final path = Path();
  final t = _Tokens(d);
  var cx = 0.0, cy = 0.0; // current point
  var sx = 0.0, sy = 0.0; // subpath start
  double? lcx, lcy; // last cubic control
  double? lqx, lqy; // last quad control
  String? cmd;
  while (true) {
    t.skipSep();
    if (t.done) break;
    if (t.isCommand) {
      cmd = t.command();
    } else if (cmd == null) {
      break;
    } else if (cmd == 'M') {
      cmd = 'L';
    } else if (cmd == 'm') {
      cmd = 'l';
    }
    final rel = cmd.toLowerCase() == cmd;
    final ox = rel ? cx : 0.0, oy = rel ? cy : 0.0;
    var resetCubic = true, resetQuad = true;
    switch (cmd.toUpperCase()) {
      case 'M':
        cx = ox + t.num();
        cy = oy + t.num();
        sx = cx;
        sy = cy;
        path.moveTo(cx, cy);
      case 'L':
        cx = ox + t.num();
        cy = oy + t.num();
        path.lineTo(cx, cy);
      case 'H':
        cx = ox + t.num();
        path.lineTo(cx, cy);
      case 'V':
        cy = (rel ? cy : 0.0) + t.num();
        path.lineTo(cx, cy);
      case 'C':
        final x1 = ox + t.num(), y1 = oy + t.num();
        final x2 = ox + t.num(), y2 = oy + t.num();
        cx = ox + t.num();
        cy = oy + t.num();
        path.cubicTo(x1, y1, x2, y2, cx, cy);
        lcx = x2;
        lcy = y2;
        resetCubic = false;
      case 'S':
        final x1 = lcx != null ? 2 * cx - lcx : cx;
        final y1 = lcy != null ? 2 * cy - lcy : cy;
        final x2 = ox + t.num(), y2 = oy + t.num();
        cx = ox + t.num();
        cy = oy + t.num();
        path.cubicTo(x1, y1, x2, y2, cx, cy);
        lcx = x2;
        lcy = y2;
        resetCubic = false;
      case 'Q':
        final x1 = ox + t.num(), y1 = oy + t.num();
        cx = ox + t.num();
        cy = oy + t.num();
        path.quadraticBezierTo(x1, y1, cx, cy);
        lqx = x1;
        lqy = y1;
        resetQuad = false;
      case 'T':
        final x1 = lqx != null ? 2 * cx - lqx : cx;
        final y1 = lqy != null ? 2 * cy - lqy : cy;
        cx = ox + t.num();
        cy = oy + t.num();
        path.quadraticBezierTo(x1, y1, cx, cy);
        lqx = x1;
        lqy = y1;
        resetQuad = false;
      case 'A':
        final rx = t.num(), ry = t.num(), rot = t.num();
        final large = t.flag(), sweep = t.flag();
        cx = ox + t.num();
        cy = oy + t.num();
        path.arcToPoint(Offset(cx, cy),
            radius: Radius.elliptical(rx, ry),
            rotation: rot,
            largeArc: large,
            clockwise: sweep);
      case 'Z':
        path.close();
        cx = sx;
        cy = sy;
      default:
        return path;
    }
    if (resetCubic) lcx = lcy = null;
    if (resetQuad) lqx = lqy = null;
  }
  return path;
}

class _Tokens {
  _Tokens(this.s);
  final String s;
  int i = 0;

  bool get done => i >= s.length;

  void skipSep() {
    while (i < s.length) {
      final c = s.codeUnitAt(i);
      if (c == 0x20 || c == 0x2C || c == 0x0A || c == 0x0D || c == 0x09) {
        i++;
      } else {
        break;
      }
    }
  }

  bool get isCommand {
    final c = s[i];
    return 'MmLlHhVvCcSsQqTtAaZz'.contains(c);
  }

  String command() => s[i++];

  bool flag() {
    skipSep();
    final c = s[i++];
    return c == '1';
  }

  double num() {
    skipSep();
    final start = i;
    if (i < s.length && (s[i] == '-' || s[i] == '+')) i++;
    var seenDot = false, seenExp = false;
    while (i < s.length) {
      final c = s[i];
      if (c.codeUnitAt(0) >= 0x30 && c.codeUnitAt(0) <= 0x39) {
        i++;
      } else if (c == '.' && !seenDot && !seenExp) {
        seenDot = true;
        i++;
      } else if ((c == 'e' || c == 'E') && !seenExp) {
        seenExp = true;
        i++;
        if (i < s.length && (s[i] == '-' || s[i] == '+')) i++;
      } else {
        break;
      }
    }
    return double.parse(s.substring(start, i));
  }
}
