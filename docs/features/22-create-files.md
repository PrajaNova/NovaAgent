# Feature 22: Create files and documents

Status: done (2026-12-16), unit-tested; phone check pending. `create_file` writes txt, md or pdf. Idea from AnythingLLM Mobile; the design below is the original.
Reference: `Mintplex-Labs/anythingllm-mobile`, GPL-3.0, idea only. Their registry names `createTextFile`, `createPdfFile`, `createDocxFile`, `createPptxPresentation`. **Their implementations were not read.**

## Summary
"Write my trip packing list as a PDF" or "save this as a text file": the agent produces a file in a visible folder and offers to open or share it.

## Why for NovaAgent
We can find, read, open and delete files, and keep notes, but cannot make a file. It is also the natural last step of the `documents`, `research` and `summarize_content` skills.

## Design
- Tool `create_file(name, kind: txt | md | pdf, content)`. Start with txt, md and pdf: Android has `PdfDocument` built in, no library needed. docx and pptx need a library (size and licence cost): later, only if wanted.
- Writes to `Documents/NovaAgent/` through MediaStore (no storage permission on Android 10+). Name is cleaned: no path separators, no overwrite (adds `-2`).
- Result text: file name and where it is. Then `open_file` as a follow-up, which already exists.
- Content cap so a small model cannot write a 5 MB file by mistake.

## Safety
SAFE tier (only creates a new file in its own folder, never overwrites). Content written from web or file text keeps the untrusted tag rules ([11](11-risk-gate-and-untrusted-tags.md)).

## Prerequisites
None. Skills `documents` and `research` become the first users.

## Tests
Name sanitising, no overwrite, content cap, PDF page break on long text.

## Open questions
Do we need docx or pptx at all? A PDF opens everywhere.
