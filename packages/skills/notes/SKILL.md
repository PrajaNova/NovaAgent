---
name: Notes
description: Save, list or delete notes, or forget a saved fact about the user.
tools: notes, forget
examples: jot down pick up dog food | list all my saved memos | remove note number four | forget my old home address | save a quick note garage code | lemme see my notes | delte memo number two | take a nte buy batteries | forget what I said about my pet | erase my old job from memory | show saved notes list | pin down this reminder as a note
search: quick note | saved memo | jot down | scratchpad | notepad | note list | remove memo entry | sticky note | forget personal fact | erase memory | clear saved preference | sveh note | forgt | ntes
---
1. To save a note, call notes with action save and text.
2. To view saved notes, call notes with action list.
3. To delete a note, call notes with action list first if you need its id, then action delete with id.
4. To forget something you remember about the user, call forget with what in a few words.
Example, user: save a note: buy milk -> call notes with action=save and text=buy milk.
Reply in one short sentence confirming the note, listing the notes, or confirming what was deleted.
