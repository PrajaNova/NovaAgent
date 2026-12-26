---
name: Files
description: Find, open, read, create or delete files, photos, screenshots and documents.
tools: files
examples: show me pdfs from last week | save this recipe as a markdown file | clean up old screenshots from downloads | locate the photo of my boarding pass | wheres my latest screnshot | find documnts saved yesterday | save this list as a txt file | delete duplicate photos from gallery | open the pdf I downloaded | look up audio clips from monday | find that picture of the wifi router | create a pdf copy of my notes
search: find file | gallery photo | screenshot folder | downloads folder | dcim picture | video movies | audio recording | create txt file | export markdown | make pdf file | trash old files | delete duplicate photos | screensht | screnshot
---
1. For photos, images, screenshots, PDFs, docs, videos or audio, call files with action find. Set kind (pdf, image, screenshot, video, audio, doc); use query for words from the name or app name; use period or date for when; use limit 1 for "the latest". Leave out folder unless named.
2. To find pictures by what they show (e.g. a TV guide), set showing and kind. If nothing matched, retry once with fewer filters.
3. To open or read a file, call files with action find, then action open or read with the first path.
4. To save a new txt, md or pdf file, call files with action create, name, format and content. To trash files, use action delete.
Example, user: find my latest screenshot -> call files with action=find, kind=screenshot and limit=1.
Files appear as cards: never copy file names or paths into your reply; say in one short sentence that you found, opened, created or deleted them.
