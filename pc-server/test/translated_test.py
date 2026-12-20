"""Books translated into plain text (2026-12-20): "Loudbook audiobooks\\translated\\<book>\\NNNN - <chapter>.txt" are listed
for the phone as a text book (each word of the folder's name capitalised) and each chapter is served as a .text.json made
from its .txt; a root book folder of the same name wins; nothing outside the folder can be asked for.
Run from the repo: python3 pc-server/test/translated_test.py"""
import json, os, sys, tempfile, types
T = tempfile.mkdtemp()
os.environ["LOUDBOOK_STATE"] = T + "/state"; os.environ["LOUDBOOK_BOOKS"] = T + "/books"
sys.modules.setdefault("soundfile", types.ModuleType("soundfile"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import loudbook_server as ls
B = ls.BOOKS; src = os.path.join(B, "translated", "one skill point per second"); os.makedirs(src)
open(os.path.join(src, "0001 - Chapter 1 - A Cheat.txt"), "w", encoding="utf-8").write("Chapter 1: A Cheat!\r\n\r\nA parallel world.\n\n\"Stand up!\"\n")
open(os.path.join(src, "0002 - Chapter 2 - Goals.txt"), "w", encoding="utf-8").write("Chapter 2: Goals\n\nFireball first.\n")
open(os.path.join(src, "notes.txt"), "w").write("not a chapter")
os.makedirs(os.path.join(B, "translated", "Handbook only"))
fails = []
def check(what, ok, got=""):
    print(("ok   " if ok else "FAIL ") + what + (f"  ({got})" if not ok else ""))
    if not ok: fails.append(what)
books = {b["name"]: b for b in ls.Books.finished()}
check("listed with its name capitalised", "One Skill Point Per Second" in books, list(books))
check("a folder with no chapters isn't", "Handbook only" not in books and "handbook only" not in books, list(books))
fs = [x["p"] for x in books.get("One Skill Point Per Second", {"files": []})["files"]]
check("its chapters as .text.json, in order, not other .txt files", fs == ["One Skill Point Per Second/0001 - Chapter 1 - A Cheat.text.json", "One Skill Point Per Second/0002 - Chapter 2 - Goals.text.json"], fs)
f = ls.Books.file_for(fs[0])
d = json.loads(f[1]) if isinstance(f, tuple) else {}
check("chapter made from the .txt: title, a paragraph a line", d.get("title") == "Chapter 1 - A Cheat!" and d.get("blocks") == ["Chapter 1: A Cheat!", "A parallel world.", "\"Stand up!\""], d)
check("its PC recording's place", d.get("recording") == "One Skill Point Per Second (Kokoro)/0001 - Chapter 1 - A Cheat", d.get("recording"))
check("listed size = what is sent", books["One Skill Point Per Second"]["files"][0]["bytes"] == len(f[1]))
check("not other files", ls.Books.file_for("One Skill Point Per Second/notes.text.json") is None and ls.Books.file_for("One Skill Point Per Second/../x.text.json") is None)
# a root folder of the same name (the book converted by hand) wins
os.makedirs(os.path.join(B, "One Skill Point Per Second")); open(os.path.join(B, "One Skill Point Per Second", "0001 - X.text.json"), "w").write("{}")
books = {b["name"]: b for b in ls.Books.finished()}
check("a root book folder of that name wins", [x["p"] for x in books["One Skill Point Per Second"]["files"]] == ["One Skill Point Per Second/0001 - X.text.json"])
check("... and its own file is served", isinstance(ls.Books.file_for("One Skill Point Per Second/0001 - X.text.json"), str))
print("translated:", "FAILED " + str(len(fails)) if fails else "all right"); sys.exit(1 if fails else 0)
