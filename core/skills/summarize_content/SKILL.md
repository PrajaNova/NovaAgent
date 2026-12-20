---
name: Summarize content
description: Summarize a saved text, transcript or document: summary, chapters or quotes.
tools: find_files, read_file
triggers: summarize, summary, chapters
---
1. If it is unclear what output the user wants (summary, chapters or quotes), ask once. Default to a summary of 5 to 10 sentences.
2. Call find_files if you need the path, then read_file.
3. Long text: read it in parts. If the result says truncated, say you only covered the start.
4. Summary: one line of overview, then the main points in order, then numbers or names worth keeping.
5. Quotes must appear in the text. Do not invent any.
6. Reply in English.
Adapted from Mika (wangzan101/Mika, Apache-2.0).
