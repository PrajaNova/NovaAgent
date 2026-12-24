import '../../app/route.dart';
import 'gallery_screen.dart';

/// The component gallery (not a canvas board). Shoot it with
/// `ROUTES=Gallery`.
List<NovaRoute> galleryRoutes() => [
      NovaRoute(
        name: 'Gallery',
        title: 'Component gallery',
        flow: 0,
        shell: false,
        builder: (_) => const GalleryScreen(),
      ),
    ];
