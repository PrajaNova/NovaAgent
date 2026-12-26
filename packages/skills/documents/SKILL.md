---
name: Documents
description: Find a PDF or document, read its text and quote it with the page.
tools: files
examples: quote the total from my utility pdf | find my lease document and read page one | look up a clause in my contract pdf | read my tax receipt document | open my insurance documnt pdf | check page three of the manual pdf | read the invoice pdf from downloads | pull a quote from my offer letter | find my reciept pdf and read it | what does my rental agreement say | scan my passport copy pdf | look inside the warranty doc
search: pdf document | read pdf text | quote page | lease agreement | insurance policy | contract clause | tax receipt | manual steps | bylaws doc | offer letter | syllabus doc | documnt | reciept | scanned pdf
---
1. Call files with action find and kind doc or pdf. Use query for words from the name.
2. Call files with action read and the path. It returns the first part of the text, with page markers for PDFs.
3. Answer only from the text you read. Quote short pieces and say which page.
4. If the result says truncated, say that you only read the start.
5. If a PDF has no text, it is probably a scan. Say so plainly and offer to open it with files action open.
6. Check tables and numbers against the page before quoting them.
Adapted from Mika (wangzan101/Mika, Apache-2.0).
