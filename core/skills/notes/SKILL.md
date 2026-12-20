---
name: Notes
description: Save, list or delete notes, or forget a saved fact about the user.
tools: note, list_notes, delete_note, forget
triggers: note, notes, jot, write down, forget
---
1. To save a note, call note with text.
2. To view saved notes, call list_notes.
3. To delete a note, call list_notes first if you need its id, then call delete_note with id.
4. To forget something you remember about the user, call forget with what in a few words.
Example, user: save a note: buy milk -> call note with text=buy milk.
Reply in one short sentence confirming the note, listing the notes, or confirming what was deleted.
