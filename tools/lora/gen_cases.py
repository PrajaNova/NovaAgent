"""Training cases for the NovaAgent LoRA experiment: request + gold plan (model-facing tools).

Names, numbers, places and topics avoid the ones in multistep_eval.rs so the eval stays held out.
"""
import json
import random
import sys

R = random.Random(7)
PEOPLE = ["Priya", "Arjun", "Neha", "Dad", "Kabir", "Meera", "Vikram", "Ananya", "Rohan", "Sara",
          "Ishaan", "Tara", "Grandma", "Aditya", "Zoya", "Karan", "Leela", "Omar", "Nisha", "Dev"]
CITIES = ["Mumbai", "Delhi", "Bengaluru", "Chennai", "Jaipur", "Kolkata", "Goa", "Hyderabad",
          "London", "Dubai", "Singapore", "Tokyo"]
TOPICS = [("cricket score India", "India beat Australia by 5 wickets in Perth"),
          ("Apple event", "Apple announces new iPad Air with M5 chip"),
          ("stock market", "Sensex closes 400 points higher at 81,200"),
          ("Formula 1", "Verstappen wins the Abu Dhabi Grand Prix"),
          ("ISRO launch", "ISRO's PSLV-C62 places 3 satellites in orbit"),
          ("electric cars", "Tata unveils a 500 km range electric hatchback"),
          ("football results", "Arsenal beat Chelsea 2-1 at the Emirates")]
APPS = ["Spotify", "Camera", "Gmail", "Maps", "Chrome", "Calculator", "Instagram"]
NOTE_ITEMS = ["pay the electricity bill", "pick up dry cleaning", "book train tickets",
              "buy a birthday gift for Neha", "renew the passport", "water the plants",
              "call the plumber", "order printer ink", "return the library books"]


def call(tool, search, own=None, **args):
    """`search` is the first query; `own` is the fallback when it doesn't offer the tool."""
    return {"tool": tool, "args": {k: v for k, v in args.items() if v is not None}, "search": search, "own": own or search}


def ans(t):
    return {"answer": t}


def mins(n):
    return f"{n} minute" + ("s" if n != 1 else "")


# ---- simple actions: (request phrase, plan step, search keyword, answer fragment)
def a_flash():
    on = R.random() < 0.7
    w = R.choice(["torch", "flashlight"])
    return (R.choice([f"turn {'on' if on else 'off'} the {w}", f"switch {'on' if on else 'off'} the {w}", f"{w} {'on' if on else 'off'}"]),
            call("phone_settings", "flashlight", action="flashlight_on" if on else "flashlight_off"),
            "flashlight", f"the {w} is {'on' if on else 'off'}")


def a_timer():
    n = R.choice([1, 3, 4, 8, 12, 15, 25, 40, 45])
    return (R.choice([f"set a timer for {mins(n)}", f"start a {n} minute timer", f"time {mins(n)} for me"]),
            call("clock", "timer", action="timer", seconds=n * 60),
            "timer", f"a {n}-minute timer is running")


def a_alarm():
    h = R.choice([5, 6, 8, 9, 10]); m = R.choice([0, 15, 45])
    hh = f"{h}:{m:02d}" if m else f"{h}"
    return (R.choice([f"set an alarm for {hh} am", f"wake me up at {hh} am", f"alarm at {hh} am"]),
            call("clock", "alarm", action="alarm", time=f"{h:02d}:{m:02d}"),
            "alarm", f"an alarm is set for {h}:{m:02d} am")


KW = {"wifi": "wifi", "bluetooth": "bluetooth", "dnd": "dnd", "dark_mode": "dark mode", "mobile_data": "mobile data", "rotation": "rotation"}


def a_toggle():
    s, word = R.choice([("wifi", "Wi-Fi"), ("bluetooth", "Bluetooth"), ("dnd", "do not disturb"),
                        ("dark_mode", "dark mode"), ("mobile_data", "mobile data"), ("rotation", "auto rotate")])
    on = R.random() < 0.5
    return (R.choice([f"turn {'on' if on else 'off'} {word}", f"switch {word} {'on' if on else 'off'}", f"{'enable' if on else 'disable'} {word}"]),
            call("phone_settings", KW[s], own="settings" if s == "rotation" else None,
                 action="turn_on" if on else "turn_off", setting=s),
            KW[s], f"{word} is {'on' if on else 'off'}")


def a_bright():
    k = R.random()
    if k < 0.45:
        n = R.choice([10, 30, 40, 60, 70, 80, 90])
        return (R.choice([f"set the brightness to {n} percent", f"make the screen {n}% bright", f"brightness {n}%"]),
                call("phone_settings", "brightness", action="brightness_set", level=n),
                "brightness", f"brightness is at {n}%")
    if k < 0.75:
        return (R.choice(["dim the screen", "make the screen darker", "lower the brightness", "turn the brightness down"]),
                call("phone_settings", "brightness", action="brightness_down"),
                "brightness", "the screen is dimmer")
    return (R.choice(["make the screen brighter", "turn the brightness up", "brighten the screen"]),
            call("phone_settings", "brightness", action="brightness_up"),
            "brightness", "the screen is brighter")


def a_volume():
    k = R.random()
    if k < 0.5:
        n = R.choice([10, 30, 40, 60, 70, 80])
        return (R.choice([f"set the volume to {n} percent", f"volume {n}%", f"put the media volume at {n}%"]),
                call("phone_settings", "volume", action="volume_set", level=n),
                "volume", f"volume is at {n}%")
    if k < 0.75:
        return (R.choice(["mute the phone", "mute the sound"]),
                call("phone_settings", "volume", action="mute"), "volume", "the phone is muted")
    return (R.choice(["turn the volume up", "make it louder"]),
            call("phone_settings", "volume", action="volume_up"), "volume", "the volume is up")


def a_media():
    act, words = R.choice([("pause", ["pause the music", "pause the song", "stop the music for now"]),
                           ("play", ["play the music", "resume the music"]),
                           ("next", ["play the next song", "skip this track"]),
                           ("previous", ["go back to the previous song", "play the last track again"])])
    return (R.choice(words), call("media", "music", action=act), "music",
            {"pause": "the music is paused", "play": "the music is playing", "next": "skipped to the next song", "previous": "playing the previous song"}[act])


def a_note():
    item = R.choice(NOTE_ITEMS)
    return (R.choice([f"save a note to {item}", f"note down: {item}", f"make a note that I need to {item}"]),
            call("notes", "note", action="save", text=item), "note", f"I saved a note: {item}")


def a_app():
    app = R.choice(APPS)
    return (R.choice([f"open {app}", f"launch {app}"]), call("open_app", "open app", name=app), "open app", f"{app} is open")


def a_remind():
    item = R.choice(NOTE_ITEMS); h = R.choice([4, 5, 6, 7]);
    when, arg = R.choice([(f"at {h} pm", f"{h}pm"), (f"tomorrow at {h} pm", f"tomorrow {h}pm"),
                          (f"at {h}:30 pm", f"{h}:30pm")])
    return (f"remind me to {item} {when}", call("clock", "reminder", action="reminder", text=item, time=arg),
            "reminder", f"I'll remind you to {item} {when}")


SIMPLE = [a_flash, a_timer, a_alarm, a_toggle, a_bright, a_volume, a_media, a_note, a_app, a_remind]
JOIN2 = ["{a} and {b}", "{a}, then {b}", "{a}. Also {b}", "please {a} and {b}", "{a} and also {b}"]
JOIN3 = ["{a}, {b} and {c}", "{a}, {b}, and then {c}", "{a}. Then {b} and {c}"]


def combined_search(keys):
    out = []
    for k in keys:
        for w in k.split():
            if w not in out:
                out.append(w)
    return " ".join(out[:3])


def multi_simple(n):
    fs = R.sample(SIMPLE, n)
    parts = [f() for f in fs]
    req = R.choice(JOIN2 if n == 2 else JOIN3).format(**dict(zip("abc", [p[0] for p in parts])))
    req = req[0].upper() + req[1:]
    plan = [dict(p[1]) for p in parts]
    plan[0]["search"] = combined_search([p[2] for p in parts])
    frag = [p[3] for p in parts]
    answer = "Done: " + (", ".join(frag[:-1]) + " and " + frag[-1] if len(frag) > 1 else frag[0]) + "."
    return {"request": req, "plan": plan + [ans(answer)]}


def single_simple():
    p = R.choice(SIMPLE)()
    req = p[0][0].upper() + p[0][1:]
    return {"request": req, "plan": [p[1], ans(f"Done: {p[3]}.")]}


def cal_then_message():
    who = R.choice(PEOPLE)
    ev, t, t12 = R.choice([("Physio", "16:30", "4:30 pm"), ("Haircut", "12:00", "12 pm"), ("Parent meeting", "17:00", "5 pm"),
                           ("Car service", "11:30", "11:30 am"), ("Yoga class", "18:00", "6 pm")])
    other = R.choice([("Standup", "09:00"), ("Lunch with the team", "13:00"), ("Team sync", "10:30")])
    events = sorted([(ev, t), other], key=lambda e: e[1])
    result = "Today: " + "; ".join(f"{b} {a}" for a, b in events)
    via = R.choice(["text", "whatsapp"])
    word = {"text": "text", "whatsapp": "WhatsApp"}[via]
    req = R.choice([f"Look at today's calendar and {word} {who} when my {ev.lower()} is",
                    f"When is my {ev.lower()} today? {word.capitalize()} {who} the time"])
    msg = f"My {ev.lower()} is at {t12} today."
    step = call("message", "message", who=who, text=msg) if via == "text" else call("whatsapp", "whatsapp", action="send", contact=who, text=msg)
    return {"request": req, "results": {"read_calendar": result},
            "plan": [call("calendar", "calendar " + ("message" if via == "text" else "whatsapp"), action="read", range="today"), step,
                     ans(f"Your {ev.lower()} is at {t12}. I sent that to {who}.")]}


def notes_delete():
    items = R.sample(NOTE_ITEMS, 3)
    ids = R.sample(range(3, 60), 3)
    result = "\n".join(f"{i + 1}. {it} (id {nid})" for i, (it, nid) in enumerate(zip(items, ids)))
    k = R.randrange(3)
    key = items[k].split()[-1]
    req = R.choice([f"Show my notes and remove the one about {key}", f"Delete my note about {key}",
                    f"List my notes, then delete the {key} one"])
    return {"request": req, "results": {"list_notes": result},
            "plan": [call("notes", "notes", action="list"), call("notes", "notes", action="delete", id=ids[k]),
                     ans(f"Deleted the note \"{items[k]}\".")]}


def web_then():
    q, head = R.choice(TOPICS)
    k = R.random()
    if k < 0.5:
        req = R.choice([f"Search for the latest {q} news and save the top result as a note",
                        f"Find {q} news and note down the headline"])
        return {"request": req, "results": {"web_search": f"1. {head} (example.com)\n2. More {q} coverage (example.org)"},
                "plan": [call("web", "web note", action="search", query=f"{q} news"), call("notes", "note", action="save", text=head),
                         ans(f"Saved a note: {head}.")]}
    who = R.choice(PEOPLE)
    req = R.choice([f"Look up the {q} news and text {who} the headline", f"Search {q} and send {who} the top story"])
    return {"request": req, "results": {"web_search": f"1. {head} (example.com)"},
            "plan": [call("web", "web message", action="search", query=q), call("message", "message", who=who, text=head),
                     ans(f"Sent {who}: {head}.")]}


def weather_then():
    city = R.choice(CITIES); temp = R.randint(18, 36); cond = R.choice(["sunny", "cloudy", "light rain", "humid"])
    who = R.choice(PEOPLE)
    res = f"1. {city} weather today: {temp}°C, {cond} (example.com)"
    if R.random() < 0.5:
        return {"request": f"What's the weather in {city} today? WhatsApp it to {who}", "results": {"web_search": res},
                "plan": [call("web", "weather whatsapp", own="weather", action="search", query=f"weather {city} today"),
                         call("whatsapp", "whatsapp", action="send", contact=who, text=f"{city} today: {temp}°C and {cond}."),
                         ans(f"It's {temp}°C and {cond} in {city}. I sent that to {who}.")]}
    return {"request": f"Check the weather in {city} and tell me if I need an umbrella", "results": {"web_search": res},
            "plan": [call("web", "weather", action="search", query=f"weather {city} today"),
                     ans(f"It's {temp}°C and {cond} in {city}. " + ("Yes, take an umbrella." if "rain" in cond else "No umbrella needed."))]}


def file_read():
    name, folder, content, summary = R.choice([
        ("budget.txt", "Documents", "Budget 2027: rent 30%, food 20%, savings 25%.", "rent is 30%, food 20% and savings 25%"),
        ("notes.md", "Download", "Trip plan: leave Friday 6 am, hotel booked in Goa.", "you leave Friday at 6 am and the hotel in Goa is booked"),
        ("todo.txt", "Documents", "1. Fix the bike 2. Email the landlord", "fix the bike and email the landlord"),
        ("minutes.txt", "Download", "Meeting minutes: launch moved to March 3.", "the launch moved to March 3")])
    path = f"{folder}/{name}"
    return {"request": R.choice([f"Open {name} from {folder} and tell me what's in it", f"What does {name} say?", f"Read {name} for me"]),
            "results": {"find_files": path, "read_file": content},
            "plan": [call("files", "files", action="find", query=name), call("files", "files", action="read", path=path),
                     ans(f"It says {summary}.")]}


def cal_then_alarm():
    first_h, first_m = R.choice([(8, 0), (9, 0), (10, 30), (7, 30), (11, 0)])
    before = R.choice([30, 60])
    tot = first_h * 60 + first_m - before
    ah, am = divmod(tot, 60)
    day = R.choice(["today", "tomorrow"])
    res = f"{day.capitalize()}: {first_h:02d}:{first_m:02d} Client call; 15:00 Review"
    return {"request": f"Check my calendar {day} and set an alarm {('an hour' if before == 60 else '30 minutes')} before my first meeting",
            "results": {"read_calendar": res},
            "plan": [call("calendar", "calendar alarm", action="read", range=day), call("clock", "alarm", action="alarm", time=f"{ah:02d}:{am:02d}"),
                     ans(f"Your first meeting is at {first_h}:{first_m:02d} am, so I set an alarm for {ah}:{am:02d} am.")]}


def notif_reply():
    who = R.choice(PEOPLE); asked = R.choice(["did you send the files?", "lunch tomorrow?", "are you free at 5?", "where are you?"])
    reply = R.choice(["Yes, sending them now", "Sure, see you then", "On my way", "Give me 10 minutes"])
    return {"request": R.choice([f"Check my notifications and reply to {who} on WhatsApp: {reply.lower()}",
                                 f"Read my notifications, then WhatsApp {who} back saying {reply.lower()}"]),
            "results": {"notifications": f"WhatsApp: {who}: {asked}"},
            "plan": [call("notifications", "notifications whatsapp", action="read"),
                     call("whatsapp", "whatsapp", action="reply", contact=who, text=reply),
                     ans(f"{who} asked \"{asked}\" and I replied: {reply}.")]}


def battery_then():
    pct = R.randint(9, 95)
    p2 = R.choice(SIMPLE[3:6])()
    return {"request": f"How much battery do I have? Also {p2[0]}",
            "results": {"device_info": f"Battery {pct}%, charging no, storage 31 GB free"},
            "plan": [dict(call("phone_settings", "battery " + p2[2], action="info")), p2[1],
                     ans(f"Battery is at {pct}%, and {p2[3]}.")]}


def screenshots_delete():
    period = R.choice([None, "today", "last_7_days"])
    phrase = {None: "", "today": " from today", "last_7_days": " from this week"}[period]
    n = R.randint(1, 5)
    files = "\n".join(f"Pictures/Screenshots/Screenshot_{R.randint(100, 999)}.png" for _ in range(n))
    word = "screenshot" + ("s" if n != 1 else "")
    return {"request": R.choice([f"Find my screenshots{phrase} and delete them", f"Delete all screenshots{phrase}"]),
            "results": {"find_files": f"Found {n} {word}:\n{files}", "delete_files": f"Deleted {n} {word}."},
            "plan": [call("files", "files", action="find", kind="screenshot", period=period),
                     call("files", "files", action="delete", kind="screenshot", period=period),
                     ans(f"Deleted {n} {word}.")]}


def event_and_reminder():
    who = R.choice(PEOPLE); h = R.choice([2, 4, 6, 7]); what = R.choice(["dinner", "coffee", "a movie", "badminton"])
    return {"request": f"Put {what} with {who} on my calendar tomorrow at {h} pm and remind me at {h - 1} pm tomorrow to get ready",
            "plan": [call("calendar", "calendar reminder", action="add", title=f"{what.capitalize()} with {who}", start=f"tomorrow {h}pm"),
                     call("clock", "reminder", action="reminder", text="Get ready", time=f"tomorrow {h - 1}pm"),
                     ans(f"Added {what} with {who} tomorrow at {h} pm, and I'll remind you at {h - 1} pm.")]}


CHAT = [("hello", "Hi! How can I help?"), ("thanks", "You're welcome!"),
        ("What is 15 times 12?", "15 times 12 is 180."), ("Who wrote Hamlet?", "William Shakespeare wrote Hamlet."),
        ("What is the boiling point of water?", "Water boils at 100°C at sea level."),
        ("Give me a synonym for happy", "Cheerful."), ("How many days are in a leap year?", "A leap year has 366 days."),
        ("good morning", "Good morning! What can I do for you?"), ("What's the capital of Japan?", "Tokyo."),
        ("Tell me a fun fact", "Octopuses have three hearts.")]


def chat():
    q, a = R.choice(CHAT)
    return {"request": q, "plan": [ans(a)]}


# ---- tools the first adapter forgot (held apart from tool_eval.rs phrasing)
def phone_call():
    who = R.choice(PEOPLE)
    return {"request": R.choice([f"Call {who}", f"Phone {who}", f"Give {who} a call", f"Ring {who} please"]),
            "plan": [call("phone_call", "call", who=who), ans(f"Calling {who}.")]}


PAGES = [("bluetooth", "Bluetooth"), ("display", "display"), ("battery", "battery"), ("sound", "sound"), ("apps", "apps")]


def settings_page():
    page, word = R.choice(PAGES)
    return {"request": R.choice([f"Open the {word} settings", f"Take me to {word} settings", f"Show the {word} settings page"]),
            "plan": [call("phone_settings", "settings " + page, action="open_page", page=page),
                     ans(f"Opened the {word} settings.")]}


YT = ["rain sounds", "piano covers", "cricket highlights", "a pasta recipe", "guitar lessons", "morning yoga", "space documentaries"]


def youtube():
    q = R.choice(YT)
    # The loop says the YouTube result itself and ends the turn, so there is no answer step.
    return {"request": R.choice([f"Search YouTube for {q}", f"Play {q} on YouTube", f"Find {q} videos on YouTube"]),
            "results": {"youtube": f"1. {q.capitalize()} (example video)\n2. More {q}"},
            "plan": [call("youtube", "youtube", action="search", query=q, index=1)]}


FILES = [("packing list", "md", ["passport", "charger", "sunscreen", "two shirts"]),
         ("guest list", "txt", ["Priya", "Arjun", "Meera", "Omar"]),
         ("weekly plan", "md", ["Monday gym", "Wednesday dentist", "Friday movie night"]),
         ("recipe", "txt", ["2 cups flour", "1 cup sugar", "3 eggs", "bake 30 minutes at 180°C"]),
         ("book ideas", "md", ["a heist in Goa", "a robot gardener", "letters from 1947"])]


def create_file():
    name, fmt, items = R.choice(FILES)
    k = R.randint(3, len(items))
    items = items[:k]
    said = ", ".join(items[:-1]) + " and " + items[-1]
    content = "\n".join(f"- {it}" for it in items)
    kind = {"md": "markdown", "txt": "text"}[fmt]
    return {"request": R.choice([f"Make a {kind} file named {name} with {said}", f"Save a {name} file: {said}",
                                 f"Create a {kind} file called {name} listing {said}"]),
            "results": {"create_file": f"Saved Documents/{name}.{fmt}"},
            "plan": [call("files", "files", action="create", name=name, format=fmt, content=content),
                     ans(f"Saved {name}.{fmt} in Documents.")]}


# ---- failures and questions: nothing found, two matches, a missing detail, no internet
def note_not_found():
    items = R.sample(NOTE_ITEMS, 2)
    gone = R.choice(["dentist", "rent", "gym", "insurance", "visa"])
    return {"request": R.choice([f"Delete my note about {gone}", f"Remove the {gone} note"]),
            "results": {"list_notes": "\n".join(f"{i + 1}. {it} (id {R.randint(3, 60)})" for i, it in enumerate(items))},
            "plan": [call("notes", "notes", action="list"),
                     ans(f"I couldn't find a note about {gone}, so I didn't delete anything.")]}


def notes_ambiguous():
    a, b = R.sample(["pay the water bill", "pay the phone bill", "split the dinner bill"], 2)
    return {"request": R.choice(["Delete my note about the bill", "Remove the bill note"]),
            "results": {"list_notes": f"1. {a} (id {R.randint(3, 30)})\n2. {b} (id {R.randint(31, 60)})"},
            "plan": [call("notes", "notes", action="list"),
                     ans(f"Two notes mention a bill: \"{a}\" and \"{b}\". Which one should I delete?")]}


def files_not_found():
    name = R.choice(["taxes.pdf", "resume.docx", "lease.pdf", "itinerary.txt"])
    return {"request": R.choice([f"Find {name} and read it to me", f"What does {name} say?"]),
            "results": {"find_files": f"No files found for {name}."},
            "plan": [call("files", "files", action="find", query=name),
                     ans(f"I couldn't find {name} on your phone.")]}


def missing_detail():
    who = R.choice(PEOPLE)
    req, q = R.choice([
        (f"WhatsApp {who}", f"What should I send to {who}?"),
        (f"Text {who}", f"What should I say to {who}?"),
        ("Set an alarm", "What time should I set the alarm for?"),
        ("Start a timer", "How long should the timer be?"),
        (f"Remind me to {R.choice(NOTE_ITEMS)}", "When should I remind you?"),
    ])
    return {"request": req, "plan": [ans(q)]}


def web_offline():
    q, _ = R.choice(TOPICS)
    return {"request": R.choice([f"Search for {q} news and save the headline as a note",
                                 f"Look up {q} and note down the top story"]),
            "results": {"web_search": "No internet connection."}, "errors": ["web_search"],
            "plan": [call("web", "web note", action="search", query=f"{q} news"),
                     ans("I can't search the web right now because there's no internet connection, so I didn't save a note.")]}


# ---- light typing noise on some requests (names and numbers stay as typed)
def roughen(text):
    if R.random() < 0.5:
        text = text[0].lower() + text[1:]
        text = text.rstrip(".?!")
    for full, short in [("tomorrow", "tmrw"), ("minutes", "mins"), ("please ", ""), ("Bluetooth", "bt"),
                        (" and ", " n ")]:
        if full in text and R.random() < 0.3:
            text = text.replace(full, short, 1)
    return text


def main(n, seed):
    gens = [(multi_simple, 2, 0.28), (multi_simple, 3, 0.10), (single_simple, None, 0.10), (cal_then_message, None, 0.06),
            (notes_delete, None, 0.06), (web_then, None, 0.06), (weather_then, None, 0.05), (file_read, None, 0.05),
            (cal_then_alarm, None, 0.05), (notif_reply, None, 0.05), (battery_then, None, 0.05),
            (screenshots_delete, None, 0.03), (event_and_reminder, None, 0.03), (chat, None, 0.03),
            (phone_call, None, 0.025), (settings_page, None, 0.025), (youtube, None, 0.025), (create_file, None, 0.025),
            (note_not_found, None, 0.025), (notes_ambiguous, None, 0.02), (files_not_found, None, 0.02),
            (missing_detail, None, 0.035), (web_offline, None, 0.02)]
    R.seed(seed)
    out, seen = [], set()
    while len(out) < n:
        g, arg, _ = R.choices(gens, weights=[w for *_, w in gens])[0]
        c = g(arg) if arg else g()
        if R.random() < 0.25:
            c["request"] = roughen(c["request"])
        key = c["request"].lower().strip(" .?!")
        if key in seen:
            continue
        seen.add(key)
        out.append(c)
    json.dump(out, sys.stdout, indent=0)


if __name__ == "__main__":
    # gen_cases.py N [seed]; a validation set uses another seed (train.py drops any overlap).
    main(int(sys.argv[1]), int(sys.argv[2]) if len(sys.argv) > 2 else 7)
