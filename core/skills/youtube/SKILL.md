---
name: YouTube
description: Search YouTube, pick and play a video or song, control playback, or open a YouTube link.
tools: search_youtube, play_youtube, media, open_link
triggers: youtube, you tube, play, song, songs, video, videos
---
1. For "play X" or "search X", call search_youtube with 2 to 5 search words. Leave out "play" and "on YouTube".
2. If the user just says "play" with no song or video name, call media (play) to resume, not search_youtube.
3. If the user already picked (e.g. "play the first"), call play_youtube with that number. Otherwise reply with the search result exactly as given (its first line, then the list).
4. When the user picks a number or title in the next message, call play_youtube with that number from the list.
5. For pause, resume, next or previous, call media. Do not search again.
6. If the user gave a youtu.be or youtube.com link, call open_link with that exact link. Never open other sites.
7. If YouTube is missing or play fails, say so.
Never tap Subscribe, Join, Buy or a sign-in prompt.
