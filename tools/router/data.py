"""Generate synthetic labelled training and validation data for the NovaAgent tool router.

Outputs JSONL lines: {"text": "...", "tools": ["..."]} where `tools` uses model-facing tool
names (empty list for chit-chat, general knowledge, and hard negatives).

Names, places, URLs, and phrasing avoid tool_eval.rs and multistep_eval.rs so those stay
strictly held out. Reuses helper vocabulary/generators from tools/lora/gen_cases.py.
"""

import difflib
import re
import json
import os
import random
import sys
from pathlib import Path

# Reuse tools/lora/gen_cases.py where safe (no held-out names).
ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools" / "lora"))
import gen_cases as lora_gen  # noqa: E402

# Ensure no eval names sneak in via reused helpers.
HELD_OUT_NAMES = {"Priya", "Rahul", "Mom", "Sam", "Mehta"}
lora_gen.PEOPLE = [p for p in lora_gen.PEOPLE if p not in HELD_OUT_NAMES]

LABELS = sorted([
    "calendar",
    "change_rule",
    "clock",
    "delete_rule",
    "device_info",
    "display_sound",
    "files",
    "flashlight",
    "forget",
    "get_time",
    "list_rules",
    "maps",
    "media",
    "message",
    "notes",
    "notifications",
    "open_app",
    "open_link",
    "open_settings",
    "phone_call",
    "read_screen",
    "schedule_task",
    "send_email",
    "toggle",
    "use_app",
    "web",
    "whatsapp",
    "youtube",
])

PEOPLE = [
    "Asha", "Bala", "Chitra", "Deepak", "Elena", "Farhan", "Gita", "Harish",
    "Isha", "Jatin", "Kiran", "Lata", "Manish", "Nikhil", "Pooja", "Ramesh",
    "Sonia", "Tanvi", "Uday", "Varun", "Dad", "Uncle", "Aunt", "Grandpa",
    "Nana", "Ritu", "Sagar", "Maya", "Ben", "Claire", "Omar", "Zoya",
    "Arjun", "Neha", "Kabir", "Meera", "Vikram", "Ananya", "Rohan", "Sara",
    "my boss", "my brother", "my sister", "my cousin", "my friend", "my landlord",
]
NUMBERS = ["555 0199", "98765 43210", "020 7946 0958", "415 555 2671", "112", "800 555 0142"]
EMAILS = [
    "deepak@example.org", "hr@acme.co", "support@bank.test", "elena.k@mail.org",
    "farhan@studio.io", "accounts@office.net", "varun@corp.example", "ramesh@work.org",
]
CITIES = [
    "Mumbai", "Delhi", "Bengaluru", "Chennai", "Jaipur", "Kolkata", "Goa",
    "Hyderabad", "Kochi", "Indore", "Nagpur", "Surat", "London", "Tokyo",
    "Berlin", "Toronto", "Sydney", "Dubai", "Singapore", "Chicago",
]
PLACES = [
    "the train station", "central park", "the nearest ATM", "a petrol pump",
    "a pharmacy", "the bakery", "city hospital", "the metro station",
    "the public library", "the post office", "a coffee shop", "the bus stand",
    "Phoenix Mall", "MG Road", "the hardware store", "a grocery store",
    "the museum", "union square", "the stadium", "my office", "the gym",
    "a restaurant nearby", "the nearest clinic", "a gas station",
]
APPS = [
    "Spotify", "Chrome", "Calculator", "Gallery", "Gmail", "Slack", "Telegram",
    "Netflix", "Kindle", "Uber", "Swiggy", "Zomato", "Compass", "Recorder",
    "Calendar", "Browser", "Contacts", "Clock", "Notes", "Reddit", "Twitter",
    "LinkedIn", "Photos", "Amazon", "Flipkart", "Paytm", "Outlook", "Zoom",
]
IN_APP_TASKS = [
    ("Uber", "book a cab to the train station"),
    ("Swiggy", "order a masala dosa"),
    ("Zomato", "find vegetarian restaurants open now"),
    ("Amazon", "search for wireless earbuds"),
    ("Flipkart", "check the status of my last order"),
    ("Slack", "scroll down to the engineering channel"),
    ("Reddit", "upvote the top post on programming"),
    ("Twitter", "tap the compose button and draft a tweet"),
    ("LinkedIn", "search for product designer roles"),
    ("Netflix", "scroll to my continue watching row"),
    ("Kindle", "turn to the next chapter"),
    ("Telegram", "type hello in the family group"),
    ("Chrome", "tap the address bar and reload"),
    ("Gmail", "star the top message in primary"),
    ("Spotify", "like the song that is playing"),
    ("Maps", "zoom in on the current block"),
    ("Photos", "select the last three pictures"),
    ("Calculator", "type 450 times 18"),
    ("Settings", "scroll down to privacy"),
    ("Notes", "pin the first checklist"),
]
URLS = [
    "https://docs.python.org",
    "https://news.bbc.co.uk",
    "https://en.wikipedia.org/wiki/Solar_cell",
    "https://example.org/blog/post",
    "https://mozilla.org/en-US/",
    "https://bbc.com/news/world",
    "https://archive.org/details/texts",
    "http://localhost:8080/status",
    "https://nasa.gov/missions",
    "https://who.int/health-topics",
    "https://rust-lang.org/learn",
]
NOTE_TEXTS = [
    "pay the electricity bill", "pick up dry cleaning", "renew the passport",
    "water the balcony plants", "call the plumber", "order printer ink",
    "return the library books", "book train tickets", "buy AA batteries",
    "pack the laptop charger", "wifi password is on the router", "door code is 4821",
    "gift idea: ceramic mug", "check tire pressure", "buy cat food",
    "schedule car service", "drop off parcel", "submit expense claims",
]
FORGET_THINGS = [
    "my home address", "that I drink coffee", "my old phone number",
    "my birthday", "that I work at Acme", "my favourite color",
    "where I went to college", "my car model", "that I'm vegetarian",
    "my dog's name", "everything about my trip", "that I live in Mumbai",
    "my office location", "what I told you about my job", "my nickname",
]
FILE_NAMES = [
    "budget.txt", "taxes.pdf", "resume.pdf", "lease.docx", "itinerary.md",
    "expenses.csv", "agenda.txt", "receipt.pdf", "tickets.pdf", "contract.pdf",
    "handbook.pdf", "summary.md", "backup.json", "grades.pdf", "menu.jpg",
]
FOLDERS = ["Downloads", "Documents", "Pictures", "DCIM", "Music", "Movies"]
TOPICS = [
    "cricket score today", "gold rate in India", "monsoon forecast",
    "latest ISRO mission", "stock market close", "football results last night",
    "petrol price today", "chess world championship", "new electric car launch",
    "election updates", "dollar to rupee rate", "movie releases this Friday",
    "formula 1 standings", "tennis open final", "tech layoffs news",
]
YT_QUERIES = [
    "rain sounds for sleeping", "acoustic guitar lesson", "dal tadka recipe",
    "morning yoga stretch", "cricket match highlights", "piano jazz mix",
    "how to tie a tie", "documentary on volcanoes", "beginner chess traps",
    "origami crane tutorial", "standup comedy clips", "ambient study beats",
]
SETTINGS_PAGES = [
    ("wifi", "Wi-Fi"), ("bluetooth", "Bluetooth"), ("display", "display"),
    ("battery", "battery"), ("sound", "sound"), ("apps", "apps"),
    ("notifications", "notification"), ("location", "location"),
    ("data", "mobile data"), ("airplane", "airplane mode"),
    ("hotspot", "hotspot"), ("nfc", "NFC"), ("date_time", "date and time"),
    ("language", "language"), ("accessibility", "accessibility"),
    ("security", "security"), ("storage", "storage"), ("dnd", "do not disturb"),
    ("keyboard", "keyboard"), ("default_apps", "default apps"),
    ("developer", "developer options"),
]
TOGGLE_ITEMS = [
    ("wifi", ["Wi-Fi", "wifi", "wi-fi"]),
    ("bluetooth", ["Bluetooth", "bluetooth", "bt"]),
    ("dark_mode", ["dark mode", "night theme", "dark theme"]),
    ("mobile_data", ["mobile data", "cellular data", "data"]),
    ("dnd", ["do not disturb", "dnd", "DND mode"]),
    ("rotation", ["auto rotate", "screen rotation", "rotation lock"]),
    ("silent", ["silent mode", "silent"]),
    ("vibrate", ["vibrate mode", "vibration", "vibrate"]),
]
EVENTS = [
    "design review", "lunch with Deepak", "yoga class", "haircut",
    "car service", "project kickoff", "dinner with family", "vet visit",
    "optician appointment", "team standup", "interview", "coffee with Asha",
    "parent meeting", "piano lesson", "flight to Goa", "sprint planning",
]
MESSAGES = [
    "I'll reach in 15 minutes", "are we still on for lunch?",
    "thanks for the help", "on my way home", "can you call me later?",
    "please send the receipt", "happy birthday!", "reached safely",
    "running ten minutes behind", "don't forget the keys", "see you tomorrow",
    "just landed", "pick up bread if you can", "good luck today",
]


def ex_flashlight(r):
    on = r.random() < 0.55
    word = r.choice(["flashlight", "torch", "back light", "phone light", "lamp"])
    if on:
        return r.choice([
            f"turn on the {word}",
            f"switch the {word} on",
            f"put on my {word}",
            f"enable {word}",
            f"{word} on",
            f"light up the {word}",
            f"I need the {word} on",
            f"turn my {word} on please",
            f"flick on the {word}",
        ])
    return r.choice([
        f"turn off the {word}",
        f"switch the {word} off",
        f"shut off the {word}",
        f"disable {word}",
        f"{word} off",
        f"kill the {word}",
        f"put the {word} out",
        f"can you turn the {word} off",
    ])


def ex_display_sound(r):
    kind = r.choice(["bright_up", "bright_down", "bright_set", "vol_up", "vol_down", "vol_set", "mute"])
    pct = r.choice([10, 15, 25, 30, 40, 50, 60, 70, 75, 80, 90, 100])
    stream = r.choice(["", "media ", "alarm "])
    return {
        "bright_up": r.choice([
            "make the screen brighter", "turn up the brightness", "brighten the display",
            "increase screen brightness", "brightness up", "boost brightness",
            "the screen is too dim", "make it brighter",
        ]),
        "bright_down": r.choice([
            "dim the screen", "lower the brightness", "turn the brightness down",
            "make the display darker", "reduce brightness", "brightness down",
            "screen is too bright", "make it dimmer",
        ]),
        "bright_set": r.choice([
            f"set brightness to {pct}%", f"screen brightness {pct} percent",
            f"put the brightness at {pct}", f"make the screen {pct}% bright",
            f"adjust display brightness to {pct}%",
        ]),
        "vol_up": r.choice([
            f"turn the {stream}volume up", f"increase {stream}volume",
            "make it louder", "volume up", "raise the sound", "crank up the volume",
            "turn the sound higher",
        ]),
        "vol_down": r.choice([
            f"turn the {stream}volume down", f"lower the {stream}volume",
            "make it quieter", "volume down", "reduce the sound", "turn down the sound",
        ]),
        "vol_set": r.choice([
            f"set {stream}volume to {pct}%", f"put {stream}volume at {pct} percent",
            f"{stream}volume {pct}%", f"change {stream}volume to {pct}",
        ]),
        "mute": r.choice([
            "mute the phone", "mute the audio", "mute media volume",
            "silence the sound", "mute alarm volume", "turn off the sound",
            "shut the audio up", "mute everything",
        ]),
    }[kind]


def ex_toggle(r):
    _, words = r.choice(TOGGLE_ITEMS)
    w = r.choice(words)
    on = r.random() < 0.5
    if on:
        return r.choice([
            f"turn on {w}", f"switch {w} on", f"enable {w}", f"activate {w}",
            f"put {w} on", f"start {w}", f"can you turn on {w}",
        ])
    return r.choice([
        f"turn off {w}", f"switch {w} off", f"disable {w}", f"deactivate {w}",
        f"shut off {w}", f"turn {w} off please", f"stop {w}",
    ])


def ex_open_settings(r):
    _, word = r.choice(SETTINGS_PAGES)
    return r.choice([
        f"open {word} settings",
        f"open the {word} settings page",
        f"take me to {word} settings",
        f"show me the {word} settings",
        f"go to {word} settings",
        f"jump to {word} in settings",
        f"bring up the {word} settings screen",
        f"open system settings for {word}",
        f"open settings",
    ])


def ex_device_info(r):
    return r.choice([
        "how much battery is left", "what's my battery percentage", "check my battery level",
        "is my phone charging", "how warm is my phone", "check phone temperature",
        "is the device overheating", "how much storage is free", "how much disk space do I have",
        "check free storage", "what Android version am I on", "what version of Android is this",
        "show device info", "phone battery status", "battery health and storage",
        "am I low on battery", "how full is my storage", "check battery and charging",
    ])


def ex_clock(r):
    kind = r.choice(["alarm", "timer", "reminder"])
    h = r.choice([5, 6, 7, 8, 9, 10, 11])
    m = r.choice(["", ":15", ":30", ":45"])
    ampm = r.choice(["am", "pm"])
    n = r.choice([1, 2, 3, 5, 7, 10, 12, 15, 20, 25, 30, 45, 90])
    unit = r.choice(["seconds", "minutes", "mins", "hour"])
    item = r.choice(NOTE_TEXTS)
    when = r.choice([f"at {h}{m} {ampm}", f"tomorrow at {h}{m} {ampm}", "in 2 hours", "tonight at 9 pm", "on Friday at 10 am"])
    return {
        "alarm": r.choice([
            f"set an alarm for {h}{m} {ampm}", f"wake me up at {h}{m} {ampm}",
            f"alarm at {h}{m} {ampm}", f"add an alarm for {h}{m} {ampm} tomorrow",
            f"put an alarm on for {h}{m} {ampm}", f"set morning alarm for {h}{m} am",
        ]),
        "timer": r.choice([
            f"set a timer for {n} {unit}", f"start a {n} {unit} timer",
            f"countdown for {n} {unit}", f"time {n} {unit} for pasta",
            f"run a timer of {n} {unit}", f"timer {n} {unit}",
            f"start a stopwatch countdown for {n} minutes",
        ]),
        "reminder": r.choice([
            f"remind me to {item} {when}", f"set a reminder to {item} {when}",
            f"give me a nudge {when} to {item}", f"don't let me forget to {item} {when}",
            f"remind me {when}: {item}",
        ]),
    }[kind]


def ex_calendar(r):
    ev = r.choice(EVENTS)
    day = r.choice(["today", "tomorrow", "this week", "on Monday", "on Friday", "next Tuesday"])
    h = r.choice([9, 10, 11, 13, 14, 15, 16, 17, 19])
    ampm = "am" if h < 12 else "pm"
    h12 = h if h <= 12 else h - 12
    if r.random() < 0.5:
        return r.choice([
            f"what's on my calendar {day}", f"check my schedule for {day}",
            f"show my agenda {day}", f"any meetings {day}?",
            f"do I have any appointments {day}", f"read my calendar {day}",
            f"am I free {day}?", f"list my events for {day}",
        ])
    return r.choice([
        f"add {ev} to my calendar {day} at {h12} {ampm}",
        f"schedule {ev} {day} at {h12} {ampm}",
        f"put {ev} on my calendar for {day} at {h12} {ampm}",
        f"book {ev} {day} at {h12} {ampm}",
        f"create a calendar event for {ev} {day} at {h12} {ampm}",
        f"add an invite for {ev} {day} at {h12} {ampm}",
    ])


def ex_notes(r):
    item = r.choice(NOTE_TEXTS)
    word = item.split()[-1]
    kind = r.choice(["save", "save", "list", "delete"])
    return {
        "save": r.choice([
            f"save a note: {item}", f"make a note to {item}", f"jot down {item}",
            f"write a note saying {item}", f"note down that I need to {item}",
            f"add a memo: {item}", f"save {item} to my notes",
            f"put {item} on my scratchpad",
        ]),
        "list": r.choice([
            "show my notes", "list all my notes", "read my saved notes",
            "what notes do I have", "open my note list", "show saved memos",
        ]),
        "delete": r.choice([
            f"delete my note about {word}", f"remove the {word} note",
            f"delete note number {r.randint(1, 20)}", f"trash my note about {word}",
            f"get rid of the note saying {item}",
        ]),
    }[kind]


def ex_files(r):
    fname = r.choice(FILE_NAMES)
    folder = r.choice(FOLDERS)
    kind = r.choice(["find", "read", "open", "create", "delete"])
    ftype = r.choice(["text", "markdown", "pdf"])
    return {
        "find": r.choice([
            f"find my screenshots", f"locate {fname}", f"search my files for {fname}",
            f"show files in {folder}", f"find the PDF from yesterday",
            f"look for photos in {folder}", f"show my recent downloads",
            f"find screenshots from last week", f"where is {fname}",
        ]),
        "read": r.choice([
            f"read the file {fname}", f"what does {fname} say",
            f"read {fname} in {folder}", f"summarize the contents of {fname}",
            f"check what is inside {fname}",
        ]),
        "open": r.choice([
            f"open the file {fname}", f"open {fname} from {folder}",
            f"show me the PDF {fname}", f"open my latest screenshot",
            f"open the photo I took yesterday",
        ]),
        "create": r.choice([
            f"create a {ftype} file called packing with passport and socks",
            f"save this as a {ftype} file named summary",
            f"make a new {ftype} file for the guest list",
            f"export my list as a {ftype} document",
            f"write a {ftype} file called notes",
        ]),
        "delete": r.choice([
            f"delete the screenshots in {folder}", f"remove old screenshots",
            f"trash the duplicate photos in {folder}", f"delete {fname}",
            f"clear out screenshots from yesterday",
        ]),
    }[kind]


def ex_maps(r):
    place = r.choice(PLACES)
    city = r.choice(CITIES)
    mode = r.choice(["driving", "walking", "bicycling", "transit", "bus", "train", "metro"])
    return r.choice([
        f"directions to {place}", f"navigate to {place}",
        f"show me the way to {place}", f"show {place} on the map",
        f"take me to {city}", f"how do I get to {place} by {mode}",
        f"compare routes to {place}", f"what is the fastest route to {place}",
        f"which bus goes to {place}", f"which train goes to {city}",
        f"how long does it take to drive to {place}", f"check traffic to {place}",
        f"what's my ETA to {place}", f"find a pharmacy near me",
        f"nearby cafes", f"find {place} nearby",
    ])


def ex_web(r):
    topic = r.choice(TOPICS)
    city = r.choice(CITIES)
    url = r.choice(URLS)
    return r.choice([
        f"search the web for {topic}", f"google {topic}",
        f"look up {topic} online", f"latest news about {topic}",
        f"what's the weather in {city}", f"weather forecast for {city} tomorrow",
        f"check today's {topic}", f"search online for {topic}",
        f"read {url} and summarize it", f"fetch {url} and tell me the gist",
        f"what does the article at {url} say", f"summarize this webpage {url}",
    ])


def ex_open_link(r):
    url = r.choice(URLS)
    return r.choice([
        f"open {url}", f"open the link {url}", f"launch {url} in the browser",
        f"go to {url}", f"visit {url}", f"open this url {url}",
        f"load {url}", f"open that hyperlink in Chrome",
    ])


def ex_media(r):
    return r.choice([
        "pause the music", "pause the song", "resume the music",
        "play some music", "start playback", "play the next song",
        "skip this track", "next track please", "previous song",
        "go back to the last track", "stop playing music", "skip song",
        "unpause the audio", "continue playing my song",
    ])


def ex_open_app(r):
    app = r.choice(APPS)
    return r.choice([
        f"open {app}", f"launch {app}", f"start {app}", f"open up {app}",
        f"switch to {app}", f"bring up {app}", f"run {app}",
        f"open the {app} app", f"can you open {app}",
    ])


def ex_use_app(r):
    app, task = r.choice(IN_APP_TASKS)
    return r.choice([
        f"in {app}, {task}", f"use {app} to {task}", f"go to {app} and {task}",
        f"tap the submit button", f"scroll down on this page",
        f"scroll up a bit", f"type hello in the search box",
        f"click the confirm button", f"press the back button in {app}",
        f"{task.capitalize()} on {app}", f"operate {app} to {task}",
    ])


def ex_phone_call(r):
    who = r.choice(PEOPLE + NUMBERS)
    return r.choice([
        f"call {who}", f"phone {who}", f"ring {who}", f"dial {who}",
        f"give {who} a call", f"place a call to {who}",
        f"start a voice call with {who}", f"can you call {who}",
        f"telephone {who}",
    ])


def ex_message(r):
    who = r.choice(PEOPLE + NUMBERS)
    msg = r.choice(MESSAGES)
    return r.choice([
        f"text {who} saying {msg}", f"send a text to {who}: {msg}",
        f"send an SMS to {who} saying {msg}", f"SMS {who} that {msg}",
        f"message {who} {msg}", f"drop {who} a text: {msg}",
        f"send a text message to {who}", f"DM {who} saying {msg}",
    ])


def ex_send_email(r):
    to = r.choice(EMAILS + PEOPLE[:15])
    msg = r.choice([
        "the invoice is attached", "moving our sync to Thursday",
        "here is the quarterly update", "please confirm your address",
        "I will be on leave next week", "thanks for the quick reply",
        "sending over the draft", "can we reschedule?",
    ])
    subj = r.choice(["weekly update", "leave request", "project status", "receipt", "follow up"])
    return r.choice([
        f"email {to} that {msg}", f"send an email to {to} saying {msg}",
        f"write an email to {to} about {subj}", f"mail {to} with subject {subj}",
        f"compose a mail to {to}", f"send a mail to {to}: {msg}",
        f"draft an email to {to} saying {msg}",
    ])


def ex_whatsapp(r):
    who = r.choice(PEOPLE[:25])
    msg = r.choice(MESSAGES)
    kind = r.choice(["send", "send", "read", "summarize", "reply"])
    return {
        "send": r.choice([
            f"send a WhatsApp to {who} saying {msg}",
            f"WhatsApp {who}: {msg}",
            f"send {who} a WhatsApp message saying {msg}",
            f"message {who} on WhatsApp that {msg}",
        ]),
        "read": r.choice([
            f"read my WhatsApp messages from {who}",
            f"check what {who} sent on WhatsApp",
            f"show my latest WhatsApp chat with {who}",
            "read my recent WhatsApp messages",
        ]),
        "summarize": r.choice([
            f"summarize my WhatsApp chat with {who}",
            f"give me a summary of the WhatsApp group",
            f"recap my WhatsApp conversation with {who}",
        ]),
        "reply": r.choice([
            f"reply to {who} on WhatsApp saying {msg}",
            f"WhatsApp {who} back: {msg}",
            f"send a WhatsApp reply saying {msg}",
        ]),
    }[kind]


def ex_notifications(r):
    who = r.choice(PEOPLE[:15] + ["Slack", "Gmail", "Telegram", "Messages"])
    return r.choice([
        "what notifications do I have", "check my notifications",
        "read my unread notifications", "any missed alerts",
        "what did I miss", "give me a summary of my notifications",
        f"read notifications from {who}", f"any new alerts from {who}",
        "show my notification inbox", "suggest a reply to my latest notification",
        "what came in on my notifications", "list unread alerts",
        "reply to the notification",
    ])


def ex_read_screen(r):
    return r.choice([
        "what's on my screen", "read the screen", "read what is on screen",
        "describe what's showing right now", "list the buttons on screen",
        "inspect the current screen", "what text is visible on screen",
        "read this page on my screen", "what am I looking at",
        "tell me what's currently visible",
    ])


def ex_forget(r):
    thing = r.choice(FORGET_THINGS)
    return r.choice([
        f"forget {thing}", f"forget about {thing}",
        f"stop remembering {thing}", f"erase {thing} from your memory",
        f"remove {thing} from memory", f"delete what you remember about {thing}",
        f"unremember {thing}", f"clear the memory about {thing}",
        f"don't remember {thing} anymore", f"please forget {thing}",
    ])


def ex_schedule_task(r):
    t = r.choice(["7", "7:30", "8", "8:30", "9", "10", "21:00", "22:00"])
    day = r.choice(["every morning", "every night", "every day", "daily", "on weekdays", "on weekends", "every Monday", "every Friday"])
    who = r.choice(PEOPLE[:20])
    task = r.choice([
        "give me a briefing", "send me the top headlines", "summarize my agenda",
        "check my unread alerts", "tell me the forecast", "send me my notes",
        f"send goodnight to {who}", f"check if I have meetings",
        "give me a work update",
    ])
    return r.choice([
        f"{day} at {t}, {task}",
        f"automate this: {day} at {t} {task}",
        f"set up a recurring routine to {task} {day} at {t}",
        f"whenever {who} messages me, reply that I'm busy",
        f"when {who} texts me at night, reply I'm asleep",
        f"repeat {day} at {t}: {task}",
        f"schedule a daily task at {t} to {task}",
        f"every time {who} messages on WhatsApp, tell them I'll call back",
    ])


RULE_NAMES = [
    "morning brief", "evening summary", "weather alert", "water plants",
    "stock tracker", "bus check", "daily quote", "stretch reminder",
    "sleep reply", "night auto reply", "birthday ping", "meal plan",
    "commute report", "flight tracker", "medicine ping", "journal prompt",
    "lunch check", "reading list", "standup notes", "work summary",
]


def ex_list_rules(r):
    return r.choice([
        "list my scheduled rules",
        "show my rules",
        "what scheduled rules are saved",
        "show all active rules",
        "which routines are scheduled",
        "list my automated routines",
        "see my saved rules",
        "show me my scheduled tasks",
        "what routines do I have set up",
        "show which rules are paused",
        "display my saved schedules",
        "which rules are turned on right now",
    ])


def ex_change_rule(r):
    name = r.choice(RULE_NAMES)
    t = r.choice(["6:15", "6:45", "7:30", "8:15", "9:00", "18:30", "20:00", "21:30", "22:30"])
    day = r.choice(["weekdays", "weekends", "daily", "Mondays", "Fridays"])
    who = r.choice(PEOPLE[:20])
    msg = r.choice(["Sweet dreams", "Heading home now", "I am asleep", "Talk tomorrow", "On my way"])
    return r.choice([
        f"pause my {name} rule",
        f"pause the {name}",
        f"resume my {name} rule",
        f"turn the {name} back on",
        f"enable my {name} rule",
        f"disable the {name} routine",
        f"move my {name} to {t}",
        f"change the {name} time to {t}",
        f"shift the {name} rule to {t}",
        f"update the {name} to run on {day}",
        f"make the {name} run only on {day}",
        f"change my {name} to {day} only",
        f"only on {day}",
        f"change the {name} text to '{msg}'",
        f"update the {name} message to '{msg}'",
        f"send the {name} to {who} instead",
        f"edit the {name} rule to ask me first",
        f"switch the {name} off for now",
    ])


def ex_delete_rule(r):
    name = r.choice(RULE_NAMES)
    return r.choice([
        f"delete my {name} rule",
        f"delete the {name}",
        f"remove my {name} rule",
        f"remove the {name} routine",
        f"cancel the {name} scheduled rule",
        f"get rid of the {name} rule",
        f"delete the scheduled {name}",
        f"drop my {name} automation",
        f"erase the {name} rule",
    ])


def ex_youtube(r):
    q = r.choice(YT_QUERIES)
    return r.choice([
        f"search YouTube for {q}", f"play {q} on YouTube",
        f"find {q} videos on YouTube", f"watch {q} on YouTube",
        "pause YouTube", "resume the YouTube video",
        "go back on YouTube", "list the videos on YouTube",
        f"open YouTube and play {q}", "play the second video on YouTube",
    ])


def ex_get_time(r):
    return r.choice([
        "what time is it", "what's the time", "tell me the current time",
        "time now", "what time is it right now", "do you have the time",
        "what is today's date", "what's the date today", "what date is it",
        "what day is it today", "what day of the week is it",
        "tell me today's date and day", "current date and time",
    ])


GENERATORS = {
    "calendar": ex_calendar,
    "change_rule": ex_change_rule,
    "clock": ex_clock,
    "delete_rule": ex_delete_rule,
    "device_info": ex_device_info,
    "display_sound": ex_display_sound,
    "files": ex_files,
    "flashlight": ex_flashlight,
    "forget": ex_forget,
    "get_time": ex_get_time,
    "list_rules": ex_list_rules,
    "maps": ex_maps,
    "media": ex_media,
    "message": ex_message,
    "notes": ex_notes,
    "notifications": ex_notifications,
    "open_app": ex_open_app,
    "open_link": ex_open_link,
    "open_settings": ex_open_settings,
    "phone_call": ex_phone_call,
    "read_screen": ex_read_screen,
    "schedule_task": ex_schedule_task,
    "send_email": ex_send_email,
    "toggle": ex_toggle,
    "use_app": ex_use_app,
    "web": ex_web,
    "whatsapp": ex_whatsapp,
    "youtube": ex_youtube,
}

# Realistic no-tool examples: greetings, chit-chat, trivia, math, explanations, hard negatives.
NO_TOOL = [
    "hi", "hello", "hey", "hey there", "hiya", "yo", "good morning", "good afternoon",
    "good evening", "good night", "how are you", "how are you doing", "what's up",
    "nice to meet you", "thanks", "thank you", "thanks a lot", "thank you so much",
    "appreciate it", "bye", "goodbye", "see you later", "take care", "ok", "okay",
    "cool", "great", "got it", "sounds good", "never mind", "no problem", "sorry",
    "yes", "no", "maybe", "sure", "alright", "who are you", "what are you",
    "what can you do", "help", "are you offline", "do you run on my device",
    "tell me a joke", "make me laugh", "tell me a fun fact", "give me a riddle",
    "tell me a short story", "write a haiku about autumn", "write a poem about the ocean",
    "give me a motivational quote", "give me a tongue twister",
    "what is the capital of Japan", "what is the capital of Germany",
    "what is the capital of Brazil", "what is the capital of Canada",
    "what is the capital of Australia", "what is the capital of Italy",
    "what is the capital of Spain", "what is the capital of Egypt",
    "who wrote Hamlet", "who wrote Pride and Prejudice", "who wrote 1984",
    "who painted the Mona Lisa", "who discovered penicillin", "who invented the light bulb",
    "who invented the printing press", "when did World War II end",
    "how many planets are in the solar system", "what is the largest ocean",
    "what is the tallest mountain in the world", "what is the boiling point of water",
    "what is the freezing point of water", "what is the speed of light",
    "what is photosynthesis", "why is the sky blue", "why do leaves change color",
    "how do airplanes fly", "what causes thunder", "how many days in a leap year",
    "how many bones in the human body", "what is the chemical symbol for gold",
    "what is 12 times 9", "what is 15 percent of 200", "what is 144 divided by 12",
    "what is 25 plus 38", "what is the square root of 81", "solve 2x + 4 = 10",
    "convert 10 km to miles", "convert 30 celsius to fahrenheit",
    "how many grams in a pound", "how many seconds in an hour",
    "give me a synonym for happy", "give me an antonym for brave",
    "what does ephemeral mean", "define procrastination", "spell accommodation",
    "how do you say thank you in Spanish", "translate good morning to Japanese",
    "explain recursion simply", "what is the difference between TCP and UDP",
    "difference between a list and a tuple in Python", "explain quantum computing briefly",
    "what is inflation in economics", "how does a vaccine work",
    "why should I stretch after running", "tips for better sleep",
    "how to boil an egg", "how to brew pour over coffee", "give me a quick lunch idea",
    "what can I cook with potatoes and onions", "suggest a beginner workout routine",
    "help me brainstorm a team name", "write a polite out of office reply",
    "rewrite this sentence to sound friendlier", "pros and cons of remote work",
    "should I learn guitar or piano", "recommend a classic sci-fi novel",
    "explain the rules of chess", "how do I stay focused while studying",
    "what is the Pythagorean theorem", "why do cats purr", "how long do turtles live",
    "where do penguins live", "which continent is the Sahara in",
    "what language is spoken in Portugal", "what currency does Japan use",
    "who won the first modern Olympics", "what is a black hole",
    "what is the difference between weather and climate",
    # Hard negatives containing tool-like words:
    "what is a flashlight made of", "how does bluetooth work",
    "why do phone batteries drain in cold weather", "what does SMS stand for",
    "explain how Wi-Fi works", "what is the difference between a note and a memo",
    "who invented the telephone", "explain what an email server is",
    "write a funny message for a birthday card", "how do alarms wake the brain",
    "is dark mode actually better for your eyes", "what is a PDF file",
    "what are good morning habits", "is walking better than running for knees",
    "why do we forget our dreams", "give me tips to remember people's names",
    "explain the difference between HTTP and HTTPS", "what makes a good daily routine",
    "how loud is a jet engine in decibels", "what is the history of the calendar",
    "why do people use timers when studying", "what is a screen refresh rate",
    "how does GPS calculate location", "what does NFC stand for",
    "why is mobile data slower indoors", "what is an operating system notification",
    "tell me about the invention of YouTube", "how do podcasts differ from radio",
    "write a short caption for a travel photo", "what makes a good presentation slide",
    "give me a greeting message for a new colleague", "how do I organize my reading list",
    "what is a good bedtime routine for kids", "explain what airplane mode does",
    "why do LED lights flicker on camera", "what is the best way to pack a suitcase",
    "explain the Pomodoro technique", "what are the benefits of journaling",
    "how do maps use contour lines", "why does sound travel faster in water",
    "what is a markdown file used for", "how do I write a strong password",
    "what is the difference between storage and RAM", "why does a compass point north",
    "who created the first web browser", "what is a URL slug",
    "how should I structure a weekly review", "give me three conversation starters",
    "tell me a riddle about time", "what is the origin of the word alarm",
    "how does noise cancellation work", "why do headphones have an impedance rating",
    "what is the difference between brightness and contrast",
    "how do search engines rank pages", "what is a hyperlink",
    "why do spreadsheets use CSV format", "explain the theory of relativity",
    "what is a haiku", "how do I introduce myself in an interview",
    "write a toast for a wedding", "give me three vegetarian dinner ideas",
    "what makes good coffee", "how to get ink stains out of cotton",
    "why is honey slow to spoil", "how many weeks are in a year",
    "what is an idiom", "explain irony with an example",
    "what's the difference between affect and effect",
    "who am I talking to", "can you hear me okay", "test one two",
    "just checking in", "nevermind", "forget I asked that", "oh I see",
    "that makes sense", "interesting", "tell me more", "why is that",
    "really?", "no way", "awesome thanks", "you helped a lot",
]

HARD_NEG_TEMPLATES = [
    lambda r: f"what is {r.choice(['a battery', 'Wi-Fi', 'Bluetooth', 'a PDF', 'a URL', 'NFC', 'GPS', 'markdown', 'a timer', 'an alarm', 'dark mode', 'a browser', 'cloud storage', 'a search engine', 'a screenshot', 'an email header'])}?",
    lambda r: f"how does {r.choice(['bluetooth', 'wifi', 'GPS', 'NFC', 'a flashlight LED', 'a touchscreen', 'a speaker', 'noise cancellation', 'a calendar app', 'airplane mode', 'mobile data', 'the internet'])} work?",
    lambda r: f"who invented {r.choice(['the telephone', 'radio', 'the internet', 'email', 'the camera', 'paper', 'the compass', 'the steam engine', 'the bicycle', 'radar'])}?",
    lambda r: f"explain {r.choice(['photosynthesis', 'gravity', 'compound interest', 'binary search', 'HTTP', 'DNS', 'encryption', 'machine learning', 'supply and demand', 'plate tectonics', 'time zones', 'sound waves', 'light refraction'])}",
    lambda r: f"what is {r.randint(2, 99)} {r.choice(['plus', 'minus', 'times'])} {r.randint(2, 99)}?",
    lambda r: f"what is {r.choice([10, 15, 20, 25, 30, 50])} percent of {r.choice([60, 80, 120, 200, 250, 400, 500])}?",
    lambda r: f"write a {r.choice(['short poem', 'haiku', 'one-liner', 'caption', 'slogan'])} about {r.choice(['rain', 'coffee', 'mountains', 'morning', 'books', 'cats', 'coding', 'friendship', 'travel', 'stars'])}",
    lambda r: f"give me {r.choice(['a synonym', 'an antonym', 'a definition'])} for {r.choice(['bright', 'quiet', 'fast', 'happy', 'calm', 'ancient', 'fragile', 'vivid', 'humble', 'keen'])}",
    lambda r: f"what is the capital of {r.choice(['Norway', 'Sweden', 'Poland', 'Greece', 'Chile', 'Peru', 'Kenya', 'Egypt', 'Thailand', 'Vietnam', 'Mexico', 'Argentina', 'Portugal', 'Ireland', 'Finland'])}?",
    lambda r: f"translate {r.choice(['hello', 'thank you', 'good night', 'please', 'welcome', 'water'])} to {r.choice(['French', 'German', 'Spanish', 'Italian', 'Japanese', 'Korean'])}",
    lambda r: f"difference between {r.choice(['RAM and storage', 'HTTP and HTTPS', 'weather and climate', 'SMS and email', 'notes and reminders', 'lossy and lossless audio', 'Wi-Fi and cellular', 'JPG and PNG', 'TCP and UDP', 'latitude and longitude'])}",
]

JOIN2 = [
    "{a} and {b}",
    "{a}, then {b}",
    "{a}. Also {b}",
    "{a} and also {b}",
    "please {a} and {b}",
    "{a}; {b}",
    "{a}, and while you're at it, {b}",
    "{a} plus {b}",
]
JOIN3 = [
    "{a}, {b} and {c}",
    "{a}, {b}, and then {c}",
    "{a}. Then {b} and {c}",
    "first {a}, then {b}, and also {c}",
]


def add_typo(text: str, r: random.Random) -> str:
    words = text.split(" ")
    candidates = [i for i, w in enumerate(words) if len(w) >= 4 and w.isalpha() and "://" not in w]
    if not candidates:
        return text
    idx = r.choice(candidates)
    w = words[idx]
    op = r.choice(["swap", "drop", "double"])
    if op == "swap" and len(w) >= 4:
        p = r.randrange(1, len(w) - 1)
        w = w[:p] + w[p + 1] + w[p] + w[p + 2:]
    elif op == "drop":
        p = r.randrange(1, len(w) - 1)
        w = w[:p] + w[p + 1:]
    else:
        p = r.randrange(1, len(w) - 1)
        w = w[:p] + w[p] + w[p:]
    words[idx] = w
    return " ".join(words)


def roughen(text: str, r: random.Random) -> str:
    if r.random() < 0.55:
        text = text[0].lower() + text[1:] if text else text
        text = text.rstrip(".?!")
    if r.random() < 0.25:
        text = r.choice(["hey ", "plz ", "pls ", "can you ", "could u "]) + text
    if r.random() < 0.20:
        text = text + r.choice([" please", " pls", " thanks", " now"])
    for full, short in [
        ("tomorrow", "tmrw"),
        ("minutes", "mins"),
        ("please ", ""),
        ("Bluetooth", "bt"),
        (" and ", " n "),
        ("notifications", "notifs"),
        ("brightness", "brightnes"),
        ("message", "msg"),
    ]:
        if full in text and r.random() < 0.2:
            text = text.replace(full, short, 1)
    if r.random() < 0.35:
        text = add_typo(text, r)
    return text


ACTION_CLAUSES = [
    ("display_sound", "dim the screen"),
    ("display_sound", "turn up the brightness"),
    ("display_sound", "lower the volume"),
    ("display_sound", "mute the audio"),
    ("display_sound", "set brightness to 40 percent"),
    ("toggle", "turn on dark mode"),
    ("toggle", "switch off Wi-Fi"),
    ("toggle", "enable bluetooth"),
    ("toggle", "turn on do not disturb"),
    ("toggle", "turn off mobile data"),
    ("clock", "set a timer for 12 minutes"),
    ("clock", "set an alarm for 6:45 am"),
    ("media", "pause the music"),
    ("media", "skip to the next track"),
    ("open_app", "open Spotify"),
    ("open_app", "launch Chrome"),
    ("open_settings", "open display settings"),
    ("open_settings", "open storage settings"),
    ("notes", "save a note to water the plants"),
    ("notes", "jot down to pick up dry cleaning"),
    ("flashlight", "turn on the back light"),
    ("flashlight", "switch the lamp off"),
    ("flashlight", "put on my flashlight"),
    ("flashlight", "turn off my phone light"),
]

INFO_CLAUSES = [
    ("device_info", "the battery level", "my battery percentage"),
    ("device_info", "how much storage is free", "my free storage"),
    ("device_info", "whether the phone is charging", "the charging status"),
    ("device_info", "the phone temperature", "how warm the device is"),
    ("get_time", "the time", "what time it is"),
    ("get_time", "today's date", "the date today"),
    ("calendar", "what's on my calendar today", "my schedule for tomorrow"),
    ("notifications", "my unread notifications", "what alerts I missed"),
    ("notes", "what notes I have saved", "my saved memos"),
    ("read_screen", "what's on the screen", "what text is visible"),
    ("web", "the monsoon forecast", "today's cricket score"),
    ("maps", "the ETA to the train station", "traffic to my office"),
]

ACTION_INFO_TEMPLATES = [
    "{act} and tell me {info}",
    "{act} and let me know {info}",
    "{act} and check {info}",
    "{act} and show me {info}",
    "{act}, plus tell me {info_alt}",
    "{act} and also give me {info_alt}",
    "tell me {info} and {act}",
    "check {info} and {act}",
]


def paired_action_info(r: random.Random):
    """Generates '<action> and tell me <information>' style two-part requests."""
    while True:
        act_tool, act = r.choice(ACTION_CLAUSES)
        info_tool, info, info_alt = r.choice(INFO_CLAUSES)
        if act_tool == info_tool:
            continue
        # Keep the held-out conversation_eval torch+battery combo strictly out of training.
        if {act_tool, info_tool} == {"flashlight", "device_info"} and "battery" in info:
            continue
        text = r.choice(ACTION_INFO_TEMPLATES).format(act=act, info=info, info_alt=info_alt)
        return (text, [act_tool, info_tool])


def dependent_multi(r: random.Random):
    """Natural 2-tool combinations where one tool feeds the other."""
    who = r.choice(PEOPLE[:25])
    city = r.choice(CITIES)
    fname = r.choice(FILE_NAMES)
    topic = r.choice(TOPICS)
    place = r.choice(PLACES)
    choice = r.randrange(12)
    if choice == 0:
        return (f"check my calendar today and text {who} when my meeting is", ["calendar", "message"])
    if choice == 1:
        return (f"look at my calendar tomorrow and WhatsApp {who} the time", ["calendar", "whatsapp"])
    if choice == 2:
        return (f"check my calendar tomorrow and set an alarm 30 minutes before my first event", ["calendar", "clock"])
    if choice == 3:
        return (f"search the web for {topic} and save the headline as a note", ["web", "notes"])
    if choice == 4:
        return (f"what's the weather in {city}? text it to {who}", ["web", "message"])
    if choice == 5:
        return (f"read my notifications and reply to {who} on WhatsApp", ["notifications", "whatsapp"])
    if choice == 6:
        return (f"read my notifications and text {who} back", ["notifications", "message"])
    if choice == 7:
        return (f"how much battery do I have left? also dim the screen", ["device_info", "display_sound"])
    if choice == 8:
        return (f"find {fname} and email it to {who}", ["files", "send_email"])
    if choice == 9:
        return (f"get directions to {place} and remind me to leave at 5 pm", ["maps", "clock"])
    if choice == 10:
        return (f"dim the display and tell me how much storage is left", ["display_sound", "device_info"])
    return (f"switch on Bluetooth and check today's date", ["toggle", "get_time"])


def normalize_key(text: str) -> str:
    return " ".join("".join(c if c.isalnum() else " " for c in text.lower()).split())


def eval_requests() -> list[str]:
    """The held-out test requests, read only so that training data can drop look-alikes."""
    root = Path(__file__).resolve().parents[2] / "packages" / "nova-ffi" / "src"
    single = re.findall(r'^\s*\(?"([A-Z][^"]{1,})"', (root / "tool_eval.rs").read_text(), re.M)
    multi = re.findall(r'req: "([^"]+)"', (root / "multistep_eval.rs").read_text())
    assert len(single) > 30 and len(multi) > 10, "eval requests not found"
    return [plain(t) for t in single + multi]


def plain(text: str) -> str:
    return " ".join(re.sub(r"[^a-z0-9 ]", "", text.lower()).split())


def looks_like_eval(text: str, held: list[str]) -> bool:
    t = plain(text)
    for e in held:
        if t == e or (len(e) >= 12 and e in t):
            return True
        m = difflib.SequenceMatcher(None, t, e, autojunk=False)
        if m.real_quick_ratio() >= 0.8 and m.quick_ratio() >= 0.8 and m.ratio() >= 0.8:
            return True
    return False


def generate(seed: int = 42):
    r = random.Random(seed)
    examples = []
    seen = set()
    held = eval_requests()

    def add(text: str, tools: list[str], allow_rough: bool = True):
        text = text.strip()
        if not text:
            return
        if allow_rough and r.random() < 0.28:
            text = roughen(text, r)
        key = normalize_key(text)
        if not key or key in seen or looks_like_eval(text, held):
            return
        seen.add(key)
        examples.append({"text": text, "tools": sorted(set(tools))})

    # 1. Single-tool examples: generous balanced coverage of all 25 tools.
    for label in LABELS:
        gen = GENERATORS[label]
        target = 180
        attempts = 0
        count = 0
        while count < target and attempts < target * 12:
            attempts += 1
            text = gen(r)
            before = len(examples)
            add(text, [label])
            if len(examples) > before:
                count += 1

    # Also pull fresh simple single-tool examples from lora_gen.
    lora_gen.R = random.Random(seed + 101)
    for _ in range(300):
        c = lora_gen.single_simple()
        tools = sorted({s["tool"] for s in c["plan"] if "tool" in s})
        if tools and all(t in GENERATORS for t in tools):
            add(c["request"], tools)

    # 2. Multi-tool examples: 2 tools (random pairs + dependent pairs).
    for _ in range(2600):
        a, b = r.sample(LABELS, 2)
        ta = GENERATORS[a](r).rstrip(".?!")
        tb = GENERATORS[b](r).rstrip(".?!")
        # Lowercase the start of second clause for natural joining.
        tb_l = tb[0].lower() + tb[1:] if tb and tb[0].isupper() and not tb.startswith(("Wi-Fi", "Bluetooth", "WhatsApp", "YouTube", "DND", "SMS", "I ", "I'")) else tb
        text = r.choice(JOIN2).format(a=ta, b=tb_l)
        add(text, [a, b])

    for _ in range(500):
        text, tools = dependent_multi(r)
        add(text, tools)

    for _ in range(700):
        text, tools = paired_action_info(r)
        add(text, tools)

    # 3. Multi-tool examples: 3 tools.
    for _ in range(900):
        a, b, c = r.sample(LABELS, 3)
        ta = GENERATORS[a](r).rstrip(".?!")
        tb = GENERATORS[b](r).rstrip(".?!")
        tc = GENERATORS[c](r).rstrip(".?!")
        tb_l = tb[0].lower() + tb[1:] if tb and tb[0].isupper() and not tb.startswith(("Wi-Fi", "Bluetooth", "WhatsApp", "YouTube", "DND", "SMS", "I ", "I'")) else tb
        tc_l = tc[0].lower() + tc[1:] if tc and tc[0].isupper() and not tc.startswith(("Wi-Fi", "Bluetooth", "WhatsApp", "YouTube", "DND", "SMS", "I ", "I'")) else tc
        text = r.choice(JOIN3).format(a=ta, b=tb_l, c=tc_l)
        add(text, [a, b, c])

    # 4. No-tool examples (static curated + hard negative templates).
    for text in NO_TOOL:
        add(text, [], allow_rough=False)
        if r.random() < 0.6:
            add(roughen(text, r), [], allow_rough=False)

    for _ in range(1800):
        tmpl = r.choice(HARD_NEG_TEMPLATES)
        add(tmpl(r), [])

    r.shuffle(examples)
    return examples


def main():
    out_path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent / "dataset.jsonl"
    seed = int(sys.argv[2]) if len(sys.argv) > 2 else 42
    examples = generate(seed)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("w", encoding="utf-8") as f:
        for ex in examples:
            f.write(json.dumps(ex, ensure_ascii=True) + "\n")
    counts = {l: 0 for l in LABELS}
    no_tool = 0
    multi = 0
    for ex in examples:
        if not ex["tools"]:
            no_tool += 1
        else:
            if len(ex["tools"]) >= 2:
                multi += 1
            for t in ex["tools"]:
                counts[t] += 1
    print(f"Wrote {len(examples)} examples to {out_path} (no_tool={no_tool}, multi={multi})")
    print("Min/max per tool:", min(counts.values()), max(counts.values()))


if __name__ == "__main__":
    main()
