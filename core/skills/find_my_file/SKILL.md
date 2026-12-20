---
name: Find my file
description: Find a photo, screenshot, PDF or document and show it.
tools: find_files, open_file
triggers: find my file
---
1. Call find_files. Set kind. Put words from the name or an app name in query. Set period or date if the user said when. Use limit 1 for "the latest".
2. To find a picture by what it shows (for example a TV guide), set showing.
3. If nothing was found, try once more with fewer filters, then say none matched.
4. If the user wants to see it, call open_file with the first path from the result.
5. The files appear as cards. Do not copy names or paths into your reply. Say in one short sentence that you found them.
