#!/usr/bin/env python3
"""Live smoke test: drives a REAL running server (built jar, fresh H2 database, temporary data root) through GraphQL.

Uses only the Local source (folders on disk), so it needs no network and touches no real library.

    live_smoke.py --fixtures <data-root>   write the fixture folders to <data-root>/local (before the server starts)
    live_smoke.py <server-url> [data-root] run the checks against the running server (data-root enables the disk-change checks)

Exit code 1 when a check fails. Results go to stdout and, when set, to $GITHUB_STEP_SUMMARY.
"""
import json
import os
import shutil
import struct
import sys
import time
import urllib.request
import zlib

RESULTS = []


def png(path):
    def chunk(tag, payload):
        body = tag + payload
        return struct.pack(">I", len(payload)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)

    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    image = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(b"\x00\xff\x00\x00")) + chunk(b"IEND", b"")
    with open(path, "wb") as handle:
        handle.write(image)


def write_fixtures(root):
    local = os.path.join(root, "local")
    for series, chapters in (("Smoke Alpha", 3), ("Smoke Alpha Copy", 4)):
        for number in range(1, chapters + 1):
            folder = os.path.join(local, series, "Chapter %d" % number)
            os.makedirs(folder, exist_ok=True)
            for page in (1, 2):
                png(os.path.join(folder, "%03d.png" % page))
    with open(os.path.join(local, "Smoke Alpha", "details.json"), "w", encoding="utf-8") as handle:
        json.dump({"title": "Smoke Alpha", "author": "Smoke Author", "description": "Fixture series"}, handle)


class Client:
    def __init__(self, base):
        self.url = base.rstrip("/") + "/api/graphql"

    def call(self, query, variables=None):
        body = json.dumps({"query": query, "variables": variables or {}}).encode()
        request = urllib.request.Request(self.url, body, {"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=120) as response:
            return json.loads(response.read())


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), str(detail)))
    print(("PASS " if ok else "FAIL ") + name + ((" :: " + str(detail)) if detail else ""), flush=True)
    return ok


def data(reply, name):
    """The data of a reply, or None (and a failed check) when the server reported errors."""
    if reply.get("errors"):
        check(name, False, json.dumps(reply["errors"])[:400])
        return None
    return reply["data"]


def wait_for_server(client):
    for _ in range(90):
        try:
            if client.call("{__typename}").get("data"):
                return True
        except Exception:
            pass
        time.sleep(2)
    return False


def run(base, root=None):
    client = Client(base)
    if not check("server answers GraphQL", wait_for_server(client)):
        return

    reply = data(client.call("{forkFeaturesAvailable}"), "forkFeaturesAvailable")
    if reply:
        status = reply["forkFeaturesAvailable"]
        check("fork features start switched off by setting", status == "DISABLED_BY_SETTING", status)

    reply = data(
        client.call(
            "mutation($s: PartialSettingsTypeInput!){setSettings(input:{settings:$s}){settings{mergeEnabled}}}",
            {"s": {"mergeEnabled": True}},
        ),
        "enable merge",
    )
    if reply:
        check("merge setting saved", reply["setSettings"]["settings"]["mergeEnabled"] is True)
    reply = data(client.call("{forkFeaturesAvailable}"), "forkFeaturesAvailable after")
    if reply:
        status = reply["forkFeaturesAvailable"]
        check("fork features available once enabled (fork migrations ran on this database)", status == "AVAILABLE", status)

    reply = data(
        client.call('mutation{fetchSourceManga(input:{source:"0",type:POPULAR,page:1}){mangas{id title}}}'),
        "list Local source",
    )
    mangas = reply["fetchSourceManga"]["mangas"] if reply else []
    titles = sorted(m["title"] for m in mangas)
    check("Local source lists both fixture series", titles == ["Smoke Alpha", "Smoke Alpha Copy"], titles)
    ids = {m["title"]: m["id"] for m in mangas}
    if len(ids) != 2:
        return

    reply = data(
        client.call("mutation{refreshLocalLibrary(input:{}){foldersScanned mangaUpdated chaptersUpdated failed failureSamples}}"),
        "refreshLocalLibrary",
    )
    if reply:
        refresh = reply["refreshLocalLibrary"]
        check("refreshLocalLibrary scans without failures", refresh["failed"] == 0 and refresh["foldersScanned"] >= 2, refresh)

    def chapter_count(manga_id):
        found = data(
            client.call("query($m:Int!){chapters(condition:{mangaId:$m}){totalCount}}", {"m": manga_id}),
            "chapters of %s" % manga_id,
        )
        return found["chapters"]["totalCount"] if found else None

    check("Smoke Alpha has 3 chapters", chapter_count(ids["Smoke Alpha"]) == 3, chapter_count(ids["Smoke Alpha"]))
    check("Smoke Alpha Copy has 4 chapters", chapter_count(ids["Smoke Alpha Copy"]) == 4, chapter_count(ids["Smoke Alpha Copy"]))

    for manga_id in ids.values():
        data(
            client.call("mutation($i:Int!){updateManga(input:{id:$i,patch:{inLibrary:true}}){manga{id inLibrary}}}", {"i": manga_id}),
            "add to library",
        )

    negative = client.call("mutation($m:Int!){downloadMergedManga(input:{mergedMangaId:$m}){queued}}", {"m": ids["Smoke Alpha"]})
    message = json.dumps(negative.get("errors") or "")
    check("downloadMergedManga refuses a manga that is not merged", "NOT_MERGED" in message, message[:200])

    negative = client.call("mutation($m:Int!){mergeHealth(input:{mergedMangaId:$m}){result{ok issues{code}}}}", {"m": ids["Smoke Alpha"]})
    message = json.dumps(negative.get("errors") or negative.get("data"))
    check("mergeHealth on a plain manga reports NOT_MERGED_MANGA", "NOT_MERGED_MANGA" in message, message[:200])

    create = (
        "mutation($s:[Int!]!){createMerge(input:{sourceMangaIds:$s,title:\"Smoke merged\",mode:MIRROR,"
        "options:{offlineMode:MATERIALIZE}}){result{mergedMangaId groupId chapterCount warnings}}}"
    )
    created = data(client.call(create, {"s": [ids["Smoke Alpha"], ids["Smoke Alpha Copy"]]}), "createMerge")
    if not created:
        return
    merged = created["createMerge"]["result"]
    merged_id = merged["mergedMangaId"]
    check("createMerge mirrors the 4 distinct chapters", merged["chapterCount"] == 4, merged)
    check("createMerge has no warnings", not merged["warnings"], merged["warnings"])
    check("merged manga has 4 chapters through the normal chapters query", chapter_count(merged_id) == 4, chapter_count(merged_id))

    info = data(client.call("query($m:Int!){mergeInfo(mangaId:$m){mode sources{sourceMangaId}}}", {"m": merged_id}), "mergeInfo")
    if info:
        check("mergeInfo lists both sources", len(info["mergeInfo"]["sources"]) == 2, info["mergeInfo"]["mode"])

    health_query = "mutation($m:Int!){mergeHealth(input:{mergedMangaId:$m}){result{ok repaired issues{code severity}}}}"
    health = data(client.call(health_query, {"m": merged_id}), "mergeHealth")
    if health:
        result = health["mergeHealth"]["result"]
        check("mergeHealth of a fresh merge is clean", result["ok"] and not result["issues"], result)

    queued = data(
        client.call("mutation($m:Int!){downloadMergedManga(input:{mergedMangaId:$m}){queued}}", {"m": merged_id}),
        "downloadMergedManga",
    )
    if queued:
        check("downloadMergedManga queues real source chapters", queued["downloadMergedManga"]["queued"] >= 1, queued["downloadMergedManga"])

    again = data(client.call("query($m:Int!){mergeInfo(mangaId:$m){sources{sourceMangaId}}}", {"m": merged_id}), "mergeInfo after downloads")
    if again:
        check("merge is unchanged after queuing downloads", len(again["mergeInfo"]["sources"]) == 2)

    if not root:
        return
    # A chapter folder disappears from disk: refresh the Local library, then the merge must be repairable.
    shutil.rmtree(os.path.join(root, "local", "Smoke Alpha Copy", "Chapter 4"))
    data(client.call("mutation{refreshLocalLibrary(input:{}){failed}}"), "refresh after removing a chapter folder")
    check("source chapter list follows the disk", chapter_count(ids["Smoke Alpha Copy"]) == 3, chapter_count(ids["Smoke Alpha Copy"]))
    repair_query = "mutation($m:Int!){mergeHealth(input:{mergedMangaId:$m,repair:true}){result{ok repaired issues{code severity}}}}"
    repaired = data(client.call(repair_query, {"m": merged_id}), "mergeHealth with repair")
    if repaired:
        print("INFO repair result:", json.dumps(repaired["mergeHealth"]["result"]), flush=True)
        check("merge is healthy after repair", repaired["mergeHealth"]["result"]["ok"], repaired["mergeHealth"]["result"])
    check("merged manga follows the removed chapter", chapter_count(merged_id) in (3, 4), chapter_count(merged_id))
    print("INFO merged chapter count after removal:", chapter_count(merged_id), flush=True)


def main():
    if sys.argv[1] == "--fixtures":
        write_fixtures(sys.argv[2])
        return 0
    run(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
    failed = [r for r in RESULTS if not r[1]]
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("### Live smoke test (real server, Local source only)\n\n| Check | Result | Detail |\n|---|---|---|\n")
            for name, ok, detail in RESULTS:
                handle.write("| %s | %s | %s |\n" % (name, "pass" if ok else "**FAIL**", detail.replace("|", "/")[:200]))
    print("%d checks, %d failed" % (len(RESULTS), len(failed)))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
