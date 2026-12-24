import 'dart:async';
import 'dart:ui' show ImageFilter;

import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show Material, MaterialType;

import '../theme/tokens.dart';
import 'buttons.dart';
import 'surfaces.dart';

/// True when the window is phone-width (under 860px).
bool isPhoneWidth(BuildContext context) =>
    MediaQuery.sizeOf(context).width < NovaSpace.breakpoint;

/// Shows a short, self-contained choice: a bottom sheet with a drag handle
/// on a phone, a centred 440px dialog on desktop. [title] uses Title large.
/// With [alert] the surface is the near-white dialog (rename, delete) instead
/// of glass. Pops with a value of type [T].
Future<T?> showNovaSheet<T>(
  BuildContext context, {
  String? title,
  required WidgetBuilder builder,
  bool alert = false,
  String? semanticLabel,
  bool dismissible = true,
}) {
  return showGeneralDialog<T>(
    context: context,
    barrierDismissible: dismissible,
    barrierLabel: 'Close',
    barrierColor: NovaColors.scrim,
    transitionDuration: NovaMotion.of(context, NovaMotion.slow),
    pageBuilder: (ctx, _, _) => _SheetFrame(
      title: title,
      alert: alert,
      semanticLabel: semanticLabel ?? title,
      child: Builder(builder: builder),
    ),
    transitionBuilder: (ctx, anim, _, child) {
      final curved = CurvedAnimation(parent: anim, curve: NovaMotion.curve);
      if (isPhoneWidth(ctx)) {
        return SlideTransition(
          position: Tween(begin: const Offset(0, 1), end: Offset.zero).animate(curved),
          child: child,
        );
      }
      return FadeTransition(
        opacity: curved,
        child: ScaleTransition(scale: Tween(begin: 0.97, end: 1.0).animate(curved), child: child),
      );
    },
  );
}

/// What a dialog route's page needs and doesn't get from the app: a
/// transparent Material (text fields need one) and the body text style
/// (else text shows the yellow debug underline), lifted above the keyboard
/// ([NovaKeyboardLift]). Wrap every
/// `showGeneralDialog` page in it; [showNovaSheet] already does.
class NovaOverlayContent extends StatelessWidget {
  const NovaOverlayContent({super.key, required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) => Material(
        type: MaterialType.transparency,
        child: DefaultTextStyle(
          style: NovaText.body.copyWith(color: NovaColors.ink),
          child: NovaKeyboardLift(child: child),
        ),
      );
}

class _SheetFrame extends StatelessWidget {
  const _SheetFrame({required this.child, this.title, this.alert = false, this.semanticLabel});

  final Widget child;
  final String? title;
  final bool alert;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    final phone = isPhoneWidth(context);
    return NovaOverlayContent(
      child: NovaSheetSurface(
        phone: phone,
        alert: alert,
        title: title,
        semanticLabel: semanticLabel,
        child: child,
      ),
    );
  }
}

/// The sheet or dialog panel itself, without the route. Screens can use it
/// to draw a sheet in place (for canvas previews such as PlusMenu).
class NovaSheetSurface extends StatelessWidget {
  const NovaSheetSurface({
    super.key,
    required this.child,
    required this.phone,
    this.title,
    this.alert = false,
    this.semanticLabel,
  });

  final Widget child;
  final bool phone;
  final String? title;
  final bool alert;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    final radius = phone
        ? const BorderRadius.vertical(top: Radius.circular(NovaRadii.xl))
        : NovaRadii.rXl;
    final bottomInset = MediaQuery.viewPaddingOf(context).bottom;
    final content = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (phone && !alert)
          Center(
            child: Container(
              width: 36,
              height: 4,
              margin: const EdgeInsets.only(top: 6, bottom: 10),
              decoration: BoxDecoration(color: NovaColors.handle, borderRadius: BorderRadius.circular(2)),
            ),
          ),
        if (title != null)
          Padding(
            padding: alert ? const EdgeInsets.only(bottom: 16) : const EdgeInsets.fromLTRB(16, 0, 16, 8),
            child: Semantics(header: true, child: Text(title!, style: NovaText.titleLg)),
          ),
        Flexible(child: child),
      ],
    );
    final padding = alert
        ? EdgeInsets.fromLTRB(24, 24, 24, 24 + (phone ? bottomInset : 0))
        : EdgeInsets.fromLTRB(8, phone ? 0 : 16, 8, 16 + (phone ? bottomInset : 0));
    final Widget panel = alert
        ? CustomPaint(
            painter: OuterShadowPainter(radius, NovaShadows.float),
            child: Container(
              padding: padding,
              decoration: BoxDecoration(color: NovaColors.dialog, borderRadius: radius),
              child: content,
            ),
          )
        : CustomPaint(
            painter: OuterShadowPainter(radius, NovaShadows.float),
            child: ClipRRect(
              borderRadius: radius,
              child: BackdropFilter(
                filter: ImageFilter.blur(sigmaX: 24, sigmaY: 24),
                child: Container(
                  padding: padding,
                  decoration: BoxDecoration(
                    color: const Color.fromRGBO(255, 255, 255, 0.92),
                    borderRadius: radius,
                    border: Border.all(color: NovaColors.liteEdge),
                  ),
                  child: content,
                ),
              ),
            ),
          );
    final framed = Semantics(
      scopesRoute: true,
      namesRoute: true,
      explicitChildNodes: true,
      label: semanticLabel,
      child: panel,
    );
    if (phone) {
      return Align(
        alignment: Alignment.bottomCenter,
        child: ConstrainedBox(
          constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height * 0.9),
          child: SizedBox(width: double.infinity, child: framed),
        ),
      );
    }
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: ConstrainedBox(constraints: const BoxConstraints(maxWidth: 440), child: framed),
      ),
    );
  }
}

/// A dark snackbar with at most one action (Undo). Float shadow.
class NovaSnackbar extends StatelessWidget {
  const NovaSnackbar({super.key, required this.message, this.actionLabel, this.onAction});

  final String message;
  final String? actionLabel;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) => Semantics(
        liveRegion: true,
        container: true,
        child: Container(
          constraints: const BoxConstraints(minHeight: 48),
          padding: EdgeInsets.fromLTRB(18, 4, actionLabel == null ? 18 : 6, 4),
          decoration: BoxDecoration(
            color: NovaColors.ink,
            borderRadius: NovaRadii.rMd,
            boxShadow: NovaShadows.float,
          ),
          child: Row(mainAxisSize: MainAxisSize.min, children: [
            Flexible(
              child: Text(message,
                  style: NovaText.label.weight(400).copyWith(color: NovaColors.surface)),
            ),
            if (actionLabel != null) ...[
              const SizedBox(width: 12),
              NovaButton.text(
                label: actionLabel!,
                onPressed: onAction,
                textColor: NovaColors.snackbarAction,
              ),
            ],
          ]),
        ),
      );
}

/// Shows a [NovaSnackbar] above the bottom edge for [duration].
void showNovaSnackbar(
  BuildContext context,
  String message, {
  String? actionLabel,
  VoidCallback? onAction,
  Duration duration = const Duration(seconds: 4),
}) {
  final overlay = Overlay.of(context, rootOverlay: true);
  late OverlayEntry entry;
  Timer? timer;
  void remove() {
    timer?.cancel();
    if (entry.mounted) entry.remove();
  }

  entry = OverlayEntry(
    builder: (ctx) => Positioned(
      left: 16,
      right: 16,
      bottom: 24 + MediaQuery.viewPaddingOf(ctx).bottom,
      child: Center(
        child: NovaSnackbar(
          message: message,
          actionLabel: actionLabel,
          onAction: onAction == null
              ? null
              : () {
                  remove();
                  onAction();
                },
        ),
      ),
    ),
  );
  overlay.insert(entry);
  timer = Timer(duration, remove);
}

/// A centred column for full-screen moments (Welcome, Choose a model):
/// ground, safe area, a 480–520px column.
class NovaFullScreen extends StatelessWidget {
  const NovaFullScreen({super.key, required this.child, this.maxWidth = 520});
  final Widget child;
  final double maxWidth;

  @override
  Widget build(BuildContext context) => MorningGround(
        child: SafeArea(
          child: Center(
            child: ConstrainedBox(
              constraints: BoxConstraints(maxWidth: maxWidth),
              child: Padding(padding: const EdgeInsets.symmetric(horizontal: 20), child: child),
            ),
          ),
        ),
      );
}
