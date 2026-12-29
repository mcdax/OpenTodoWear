#!/usr/bin/env python3
"""Fills an empty OpenTodo server with the demo account used by the emulator tests and screenshots.

Usage: seed_server.py http://localhost:8080
Only for throwaway servers: it registers the first account, which becomes the owner.
"""
import datetime as dt
import json
import sys
import time
import urllib.error
import urllib.request
import uuid

EMAIL = "demo@example.com"
PASSWORD = "opentodowear-demo"


class Api:
    def __init__(self, base):
        self.base = base.rstrip("/") + "/api/v1"
        self.cookie = None
        self.token = None

    def call(self, method, path, body=None):
        req = urllib.request.Request(self.base + path, method=method)
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            req.add_header("Content-Type", "application/json")
        if self.token:
            req.add_header("Authorization", "Bearer " + self.token)
        elif self.cookie:
            req.add_header("Cookie", self.cookie)
        try:
            with urllib.request.urlopen(req, data, timeout=30) as res:
                if res.headers.get("Set-Cookie"):
                    self.cookie = res.headers["Set-Cookie"].split(";")[0]
                raw = res.read()
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as e:
            raise SystemExit(f"{method} {path}: {e.code} {e.read().decode()}") from e


def wait_for(base):
    for _ in range(60):
        try:
            urllib.request.urlopen(base.rstrip("/") + "/api/v1/health", timeout=5).close()
            return
        except OSError:
            time.sleep(1)
    raise SystemExit("server did not come up")


def main(base):
    wait_for(base)
    api = Api(base)
    api.call("POST", "/auth/register", {"email": EMAIL, "name": "Demo", "password": PASSWORD})
    api.token = api.call("POST", "/tokens", {"name": "seed"})["secret"]

    today = dt.date.today()

    def day(n):
        return (today + dt.timedelta(days=n)).isoformat()

    def project(name, color, **more):
        return api.call("POST", "/projects", {"name": name, "color": color, **more})["id"]

    home = project("Home", "#22a06b")
    work = project("Work", "#2f7de1")
    trip = project("Lisbon trip", "#f5a623")
    project("Books to read", "#8e5bd9")

    def label(name, color):
        return api.call("POST", "/labels", {"name": name, "color": color})["id"]

    errand = label("errand", "#e0533d")
    call = label("call", "#14a3a8")
    label("waiting", "#8792a2")

    pack = api.call("POST", "/sections", {"name": "Packing", "project_id": trip})["id"]
    book = api.call("POST", "/sections", {"name": "Bookings", "project_id": trip})["id"]

    def task(title, **more):
        return api.call("POST", "/tasks", {"title": title, **more})["id"]

    task("Send invoice to Alex", project_id=work, priority=1, due={"date": day(-1)})
    task("Water the plants", project_id=home, priority=3, due={"date": day(0)}, recurrence="every 3 days")
    task("Call the dentist", priority=2, due={"date": day(0), "time": "16:30"}, labels=[call])
    slides = task("Finish the slides for Monday's review", project_id=work, priority=1,
                  due={"date": day(0), "time": "18:00"}, deadline=day(2),
                  description="Keep it short: **three slides**, one number each.")
    task("Add the sales chart", project_id=work, parent_id=slides)
    task("Check the numbers with Sam", project_id=work, parent_id=slides)
    task("Pick up the parcel", due={"date": day(0)}, labels=[errand])
    task("Take out the recycling", project_id=home, due={"date": day(1)}, recurrence="every week")
    task("Team lunch", project_id=work, due={"date": day(1), "time": "12:30"})
    task("Renew the passport", priority=2, due={"date": day(4)}, deadline=day(12), labels=[errand])
    task("Compare phone plans")
    task("Gift idea for Kim")
    task("Look up the recipe for miso aubergine")
    task("Book the flights", project_id=trip, section_id=book, priority=1, due={"date": day(3)})
    task("Reserve the pottery workshop", project_id=trip, section_id=book)
    task("Sunscreen", project_id=trip, section_id=pack)
    task("Travel adapter", project_id=trip, section_id=pack)

    noon = dt.datetime.combine(today, dt.time(0, 5)).astimezone()
    for i, title in enumerate(["Morning run", "Reply to the landlord", "Buy coffee"]):
        done = task(title)
        api.call("PATCH", f"/tasks/{done}", {"completed_at": int(noon.timestamp() * 1000) + i})

    def habit(title, days, **more):
        """A daily habit. [days] is how it went on the last days, today at the end: "x" is kept, "-" not, a number an amount."""
        start = 1 - len(days)
        made = task(title, recurrence="every day", due={"date": day(start)}, habit=True)
        api.call("PATCH", f"/tasks/{made}", more)
        for n, what in enumerate(days, start):
            if what != "-":
                # Else the oldest open date is what the server takes as done.
                api.call("PATCH", f"/tasks/{made}", {"due": {"date": day(n)}})
                api.call("POST", f"/habits/{made}/log", {"date": day(n), **({"state": "done"} if what == "x" else {"set_amount": what})})
        api.call("PATCH", f"/tasks/{made}", {"due": {"date": day(1 if days[-1] == "x" else 0)}})

    habit("Stretch", "xxx-xxxxxx", day_part="morning", habit_color="#14a3a8")
    habit("Drink water", [8, 6, 8, 8, 8, 3], habit_amount=8, habit_unit="glasses", habit_color="#2f7de1")
    habit("Gym", "x-x---x--x-", habit_target=3, habit_period="week", habit_color="#e0533d")
    habit("Read", "x" * 14 + "-", evening=True, habit_color="#8e5bd9", habit_tiny="One page", habit_anchor="After dinner")

    urgent = api.call("POST", "/views", {"name": "Priority 1", "query": "p1", "color": "#e0533d"})["id"]
    api.call("POST", "/views", {"name": "Errands", "query": "@errand", "color": "#14a3a8"})
    # The sidebar's favourites are a preference, which only the change log can set; reminders and the time of a comment
    # are set there too.
    ops = []

    def put(entity, entity_id, **fields):
        for field, value in fields.items():
            ops.append({"id": str(uuid.uuid4()), "entity": entity, "entityId": entity_id, "field": field, "value": value,
                        "ts": int(time.time() * 1000), "device": "seed"})

    def at(n, hour, minute):
        return int(dt.datetime.combine(today + dt.timedelta(days=n), dt.time(hour, minute)).astimezone().timestamp() * 1000)

    me = api.call("GET", "/me")["user"]["id"]
    put("user_prefs", "me", favourites=f"project:{work},project:{home},label:{errand},view:{urgent}")
    # Tomorrow, so that nothing goes off while the tests run.
    lunch = next(t["id"] for t in api.call("GET", "/tasks")["tasks"] if t["title"] == "Team lunch")
    put("reminder", str(uuid.uuid4()), task_id=slides, kind="deadline", offset_minutes=-1440, fire_at=at(1, 9, 0), created_at=at(-1, 9, 0))
    put("reminder", str(uuid.uuid4()), task_id=slides, kind="absolute", offset_minutes=None, fire_at=at(1, 17, 30), created_at=at(-1, 9, 0))
    put("reminder", str(uuid.uuid4()), task_id=lunch, kind="relative", offset_minutes=-30, fire_at=at(1, 12, 0), created_at=at(-1, 9, 0))
    put("comment", str(uuid.uuid4()), task_id=slides, author_id=me, body="Sam sends the final numbers tomorrow **before noon**.", created_at=at(-1, 16, 5))
    put("comment", str(uuid.uuid4()), task_id=slides, author_id=me, body="Use the new template", created_at=at(-1, 9, 40))
    api.call("POST", "/sync", {"device": str(uuid.uuid4()), "cursor": 0, "ops": ops})
    print("seeded")


if __name__ == "__main__":
    main(sys.argv[1])
