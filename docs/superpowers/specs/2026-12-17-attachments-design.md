# Attach photos, files and scanned paper: design

Status: approved by the owner in chat and built, 2026-12-17. Unit-tested and checked on the phone; see "Measured" for what is left.

**Why:** the owner wants to give NovaAgent a photo, a document or a sheet of paper and get a summary or answers, with everything read on the phone.

## What the owner decided
- This comes before better settings and before operating any app.
- Gemma 4 E2B reads pictures and scans itself. No Google ML Kit, no Play services scanner.
- A search model finds the right part of long files.
- No internet for this feature.

## What you see
```
[▣ invoice.pdf · 6 pages  ✕]
 +  Ask NovaAgent…                 (mic)

 + opens:  Photo · File · Scan paper
```
- **Photo:** Android's photo picker. **File:** Android's file picker (pdf, txt, md, csv, json). **Scan paper:** the phone's own camera app takes the picture, so NovaAgent needs no camera permission.
- One attachment at a time. Adding another replaces it.
- Sending with no words means "Summarise this".
- The chip stays after sending. While it is there, questions are answered from the attachment. ✕ or a new chat removes it.
- The user's message in the chat shows the attachment's name.
- Long work shows progress ("Reading page 3 of 6…") and Stop works.

## How it works
| Input | What happens |
|---|---|
| Photo or scan | The picture goes to Gemma with the question. A follow-up sends the picture again, so no detail is lost in a note. |
| Text file or PDF with text | The text is extracted (PdfBox, already in the app). If it fits the context window, Gemma gets all of it. |
| Long file, summary | Gemma summarises it part by part, then combines the parts. |
| Long file, question | The text is split into pieces of about 1,200 characters. The search model picks the closest ones, and Gemma answers from them, naming the page for PDFs. |
| Scanned PDF (no text) | Each page is drawn as a picture (Android `PdfRenderer`) and Gemma writes out its text. After that it is treated like a text file. |

- **Summary or question:** no words, or words like summarise, overview, "what is this about" mean a summary. Anything else is a question.
- **Plain commands still work:** for a follow-up, `LocalParser` runs first ("set a timer for 5 minutes"). It is skipped for the message that brings the attachment.
- **Separate from the tool loop:** attachment turns run in their own class with a short prompt, like `ScreenTask`, and are called from `AgentEngine`.

## Search model
EmbeddingGemma 2 Text 270M (`litert-community/embeddinggemma-2-text-270m-litert-lm`, Apache-2.0, not gated), 165 MB, the general CPU/GPU file. The LiteRT-LM 0.20.1 library already in the app has the `EmbeddingEngine` class for it, so there is no new library. PocketClaw's Gecko would need Google's separate RAG library.

- Downloaded once from Settings through the existing model download code, with a pinned revision and SHA-256. It is only needed for questions about long files; without it, NovaAgent says so and offers the download.
- Runs on the CPU, loaded for the search and closed afterwards, so it doesn't stay in memory next to Gemma.
- Use the prefixes from its model card: `task: search result | query: ` and `title: none | text: `.
- Vectors are kept in memory for the current attachment only. No database.

## Safety and privacy
- Attachment turns offer Gemma no tools, so text in a file can't start an action or a web search.
- Attachment text is marked untrusted, and the reply counts as tainted: later actions in that chat need a tap, as after `read_file`.
- Facts are learned only from what the user typed, never from the attachment.
- The attachment is copied to the app's private cache, and deleted on ✕, on a new chat and at app start.

## Limits
- 40 MB per file, 100 pages or 200,000 characters of text, 10 pages for scanned PDFs. When a limit cuts something, the reply says so.
- Password-protected PDFs aren't supported.
- Pictures need Gemma on the GPU. With Qwen or on the CPU, NovaAgent says which model to choose.
- Replies in English, as everywhere else in NovaAgent.

## Not included
Several attachments at once, Word or Excel files, sharing into NovaAgent from other apps, straightening or cropping scans, keeping attachments across chats.

## Approaches considered
1. **Gemma reads everything, plus a search model (picked):** nothing from Google services and works offline. Slower on scanned pages, and may misread small print.
2. **ML Kit reads the text, Gemma summarises:** probably better on receipts and dense pages, but adds Google libraries. Rejected by the owner.
3. **Gemma only, no search model:** simplest, but weak for questions about long files.

## Build order
1. **Photo and Scan paper**, with the chip and the attachment turn. Then a check on the S22 Ultra with about 10 real pictures: receipt, letter, screenshot, handwritten note, ordinary photos. Numbers and names are compared with the original.
2. **Text files and PDFs**, including part-by-part summaries and scanned pages.
3. **Search model** for questions about long files.

If step 1 shows Gemma misreads dense pages, try sending the page in two or three strips before going on.

## Measured on the S22 Ultra (2026-12-17, Gemma 4 E2B on the GPU, made-up documents)
- Pictures (receipt, letter, handwriting font): every name, number and date correct. First answer 4 to 11 s, follow-ups about 3 s.
- Scanned PDF: about 7 s for one page, correct.
- 30-page PDF, summary: about 60 s; it missed one of four planted facts and spent space on unimportant counts.
- 30-page PDF, questions with the search model: 5 of 5 right, including "not in the text". First question 26 s (indexing), then about 2 s.
- NovaAgent used about 4 GB of memory.

Not checked yet: Scan paper (the camera), photos of real paper and real handwriting, scans of several pages, password-protected PDFs, pictures with Qwen.

## Settled while building
- In a chat that quotes an attachment, `web_search` and `fetch_page` need a tap when the model asks for them: a search could carry details off the phone.
- The built-in Qwen can't see. Pictures then get a message with a button to Settings → Phone brain; no second built-in model was added.
- The attachment goes when its chat is cleared, unless it wasn't sent yet.
- A follow-up sees only earlier questions and answers about the same attachment, and no saved facts.
- A **Summarise** chip sends a new attachment without words, since the bar has no send button.

## Left to the builder
Class and file names, prompt wording, part sizes, how many pieces to fetch, picture size sent to Gemma, icons. Follow the existing glass style. Build test-first.
