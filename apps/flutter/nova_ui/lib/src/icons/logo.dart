import 'package:flutter/widgets.dart';

import '../theme/tokens.dart';
import 'svg_path.dart';

// The PrajaNova mark from the design system (Logos), view box 212 212 600 600.
const _logoPaths = [
  'M527.39,340.86c60.44,6.11,120.58,47.27,139.92,106.14,4.05,12.34,11.23,35.22-8.86,35.81-21.11.62-23.89-24.26-32.13-38.79-58.82-103.67-218.48-76.78-244.39,38.71-24.68,110.02,85.78,198.5,187.93,153.17.61-2.6-.87-2.75-2.35-4.01-8.86-7.58-33.35-27.05-43.87-28.47-23.36-3.14-33.78-.32-55.78-13.71-84.88-51.63-39.67-178.81,61.22-166.17,29.19,3.66,62.21,29.65,68.76,58.89,4.2,18.79-.54,44.41,23.88,51.29,28.29,7.96,34.08-16.03,54.97-25.7,10.09-4.67,21.37-5.55,32.16-7.55,4.29-3.54,4.77-9.29,7.6-13.68,31.92-49.61,106.47-9.36,85.29,45.57-12.45,32.27-55.43,40.39-79.25,15.47-8.94-9.35-5.66-18.44-21.06-16.5-28.07,3.54-22.49,22.22-29.03,43.29-18.6,59.88-82.13,103.99-143.74,108.71l-1.38,26.8c54.79,19.99,40.48,100.22-19.15,96.02-43.83-3.09-61.13-59.4-26.86-86.53,5.28-4.18,10.81-5.74,16.09-9.44l-.42-26.14c-60.23-9.27-117.51-44.97-141.47-102.48-7.18-17.24-10.4-34.57-13.84-52.82l-28.24-.38c-11.62,36.51-59.42,46.84-83.87,16.04-27.35-34.46-.18-84.81,44.25-79.7,20.04,2.3,31.88,16.17,41.13,32.7l26.72.33c5.3-37.38,17.48-70.77,42.41-99.41,29.26-33.61,69.12-51.06,112.88-57.31l.45-28.3c-44.98-12.91-45.37-78.16-.62-92.42,39.2-12.49,74.8,21.59,62.79,61.37-4.94,16.37-17.31,24.6-31.54,32.28l-.61,26.91ZM637.93,573.53c-25.54,2.19-52.36-9.23-65.83-31.33-15.62-25.63-5.72-62.68-41-76.72-56.95-22.67-97.09,52.97-51.27,88.15,20.45,15.7,40.1,5.57,61.64,13.52,19.19,7.09,33.12,24.64,49.78,33.9,21.4,11.89,41.18-7.39,46.68-27.53Z',
  'M334.05,623.5c19.43-3.17,24.84,19.65,37.19,31.63,14.15,13.71,40.54,16.56,28.19,42.26-20.73,43.13-93.42,26.45-96.26-25.23-1.06-19.23,9.88-45.23,30.88-48.65Z',
  'M681.53,623.48c13.94-2.83,30.52,10.66,36.09,22.83,15.85,34.58-10.66,74.94-48.16,75.74-17.16.37-42.21-11.98-45.36-30.44-4.19-24.61,12.52-21.15,26.62-33.69,9.71-8.63,20.57-32.36,30.81-34.45Z',
  'M660.29,303c40.98-5.52,72.62,36.07,55.93,74.36-3.72,8.54-13.96,19.75-23.22,22.16-23.9,6.23-25.32-12.65-38-26.73-2.66-2.96-6.31-6.6-9.5-8.94-12.42-9.1-26.29-8.1-22.51-28.68,3.1-16.88,20.81-29.96,37.3-32.18Z',
  'M350.95,397.15c-14.54,13.37-38.52-7.94-43.73-22.63-14.95-42.15,26.12-84.12,68.32-68.32,9.93,3.72,20.46,12.33,24.42,22.39,10.36,26.34-9.44,26.09-24.41,38.56-10.57,8.8-16.22,22.31-24.6,30.01Z',
];

Path? _logo;
Path get _logoPath {
  return _logo ??= () {
    final p = Path();
    for (final d in _logoPaths) {
      p.addPath(parseSvgPath(d), Offset.zero);
    }
    return p;
  }();
}

/// The NovaAgent (PrajaNova) mark in indigo. 24 in the sidebar, 22 beside
/// replies, 36–48 on Home and Welcome. Never recolour it.
class NovaLogo extends StatelessWidget {
  const NovaLogo({super.key, this.size = 24, this.color = NovaColors.indigo});

  final double size;

  /// Indigo, or white only on the indigo voice bubble.
  final Color color;

  @override
  Widget build(BuildContext context) => ExcludeSemantics(
        child: CustomPaint(size: Size.square(size), painter: _LogoPainter(color)),
      );
}

class _LogoPainter extends CustomPainter {
  _LogoPainter(this.color);
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final s = size.shortestSide / 600;
    canvas.save();
    canvas.scale(s);
    canvas.translate(-212, -212);
    canvas.drawPath(_logoPath, Paint()..color = color..isAntiAlias = true);
    canvas.restore();
  }

  @override
  bool shouldRepaint(_LogoPainter old) => old.color != color;
}

/// Logo and the "NovaAgent" wordmark, as at the top of the sidebar.
class NovaWordmark extends StatelessWidget {
  const NovaWordmark({super.key});

  @override
  Widget build(BuildContext context) => Semantics(
        label: 'NovaAgent',
        excludeSemantics: true,
        child: Row(mainAxisSize: MainAxisSize.min, children: [
          const NovaLogo(size: 24),
          const SizedBox(width: 10),
          Text('NovaAgent', style: NovaText.wordmark),
        ]),
      );
}
