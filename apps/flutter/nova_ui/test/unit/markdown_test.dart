import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

void main() {
  test('blocks', () {
    final b = Markdown.parse('# Title\n\nSome **bold** and [a link](https://x.y).\n\n- one\n- two\n\n```dart\ncode\n```\n\n---');
    expect(b[0], isA<MdHeading>().having((h) => h.level, 'level', 1));
    final p = b[1] as MdParagraph;
    expect(p.spans.whereType<MdBold>(), hasLength(1));
    expect(p.spans.whereType<MdLink>().single.url, 'https://x.y');
    expect((b[2] as MdBullet).items, hasLength(2));
    expect(b[3], isA<MdCode>().having((c) => c.text, 'text', 'code').having((c) => c.lang, 'lang', 'dart'));
    expect(b[4], isA<MdRule>());
  });

  test('table and numbered list', () {
    final b = Markdown.parse('| A | B |\n|---|---|\n| 1 | 2 |\n\n3. three\n4. four');
    final t = b[0] as MdTable;
    expect(t.header, hasLength(2));
    expect(t.rows, hasLength(1));
    expect(b[1], isA<MdNumbered>().having((n) => n.start, 'start', 3));
  });

  test('unclosed markers stay text', () {
    final p = Markdown.parse('a * b and `c') .single as MdParagraph;
    expect(mdPlainText(p.spans), 'a * b and `c');
  });

  test('speakable drops markup', () {
    expect(Markdown.speakable('**Done.** See [the note](https://x.y)'), isNot(contains('*')));
    expect(Markdown.speakable('**Done.** See [the note](https://x.y)'), isNot(contains('https')));
  });

  test('only http(s) links are safe', () {
    expect(isSafeHttpUrl('https://example.com'), isTrue);
    expect(isSafeHttpUrl('javascript:alert(1)'), isFalse);
    expect(isSafeHttpUrl('file:///etc/passwd'), isFalse);
  });
}
