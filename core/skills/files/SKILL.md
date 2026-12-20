---
name: Files
description: Find, open, read, create or delete files, photos, screenshots and documents.
tools: find_files, open_file, read_file, create_file, delete_files
triggers: file, files, photo, photos, picture, pictures, image, images, screenshot, screenshots, download, downloads, csv, txt, delete, remove, erase, create, export
---
1. For photos, images, screenshots, PDFs, docs, videos or audio, call find_files. Set kind (pdf, image, screenshot, video, audio, doc); use query for words from the name or app name; use period or date for when; use limit 1 for "the latest". Leave out folder unless named.
2. To find pictures by what they show (e.g. a TV guide), set showing and kind. If nothing matched, retry once with fewer filters.
3. To open or read a file, call find_files, then open_file or read_file with the first path.
4. To save a new txt, md or pdf file, call create_file with name, kind and content. To trash files, call delete_files.
Example, user: find my latest screenshot -> call find_files with kind=screenshot and limit=1.
Files appear as cards: never copy file names or paths into your reply; say in one short sentence that you found, opened, created or deleted them.
