---
name: Documents
description: Find a PDF or document, read its text and quote it with the page.
tools: find_files, read_file, open_file
triggers: pdf, pdfs, document, documents, doc, docs, quote
---
1. Call find_files with kind document or pdf. Use query for words from the name.
2. Call read_file with the path. It returns the first part of the text, with page markers for PDFs.
3. Answer only from the text you read. Quote short pieces and say which page.
4. If the result says truncated, say that you only read the start.
5. If a PDF has no text, it is probably a scan. Say so plainly and offer to open it with open_file.
6. Check tables and numbers against the page before quoting them.
Adapted from Mika (wangzan101/Mika, Apache-2.0).
