"""Offline contract tests for the listnr-only resolver (no live Instagram calls)."""
import json
import asyncio
import os
import re
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

# The server refuses to sign media URLs without this variable, by design.
os.environ.setdefault("NADA_MEDIA_SECRET", "unit-test-only-not-a-real-key")

import server

ROOT = Path(__file__).resolve().parents[1]
VIDEO = "https://scontent-ord5-2.cdninstagram.com/o1/v/t2/f2/m86/example.mp4?_nc_cat=106&vs=keep-me"
THUMB = "https://scontent-ord5-1.cdninstagram.com/example.jpg?_nc_cat=101"


@pytest.fixture
def client(monkeypatch):
    calls = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        if str(request.url) == server.QUICKSAVE_ENDPOINT:
            assert json.loads(request.content) == {
                "url": "https://www.instagram.com/reel/DeuaqiVAi_6/",
            }
            return httpx.Response(200, json={"formats": [
                {"type": "video", "url": VIDEO, "height": 1280},
                {"type": "image", "url": THUMB},
            ], "thumbnail": THUMB})
        assert str(request.url) == server.LISTNR_ENDPOINT
        assert request.headers["accept"] == "application/json"
        assert request.headers["content-type"] == "application/json"
        assert request.headers["origin"] == "https://listnr.ai"
        assert request.headers["referer"] == "https://listnr.ai/"
        assert "Chrome/139.0.0.0" in request.headers["user-agent"]
        assert json.loads(request.content) == {
            "url": "https://www.instagram.com/reel/DeuaqiVAi_6/",
            "platform": "instagram",
            "type": "video",
        }
        return httpx.Response(200, json={"url": VIDEO, "data": {"thumb": THUMB}})

    monkeypatch.setattr(server.ig, "client", httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    with TestClient(server.app) as c:
        yield c, calls


def test_resolve_maps_one_original_video_and_preserves_query(client):
    c, calls = client
    r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 200
    body = r.json()
    assert body["ok"] is True
    assert body["shortcode"] == "DeuaqiVAi_6"
    assert len(body["media"]) == 1
    media = body["media"][0]
    assert media["kind"] == "video"
    assert media["quality"] == "original"
    assert media["downloadUrl"] == VIDEO
    assert media["ext"] == "mp4"
    assert server.unsign_url(media["file"]) == VIDEO
    assert body["resolver"] in ("listnr", "quicksave")
    assert server.unsign_url(media["preview"]) == THUMB
    assert {str(r.url) for r in calls} == {server.LISTNR_ENDPOINT, server.QUICKSAVE_ENDPOINT}


@pytest.mark.parametrize("payload", [{}, {"url": ""}, {"url": None}, {"url": []}, {"data": {"thumb": THUMB}}])
def test_missing_url_is_existing_error_not_crash(monkeypatch, payload):
    monkeypatch.setattr(
        server.ig, "client",
        httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(200, json=payload))),
    )
    with TestClient(server.app) as c:
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 404
    assert r.json() == {"ok": False, "error": "empty"}


def test_non_200_is_existing_error(monkeypatch):
    monkeypatch.setattr(
        server.ig, "client",
        httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(503, text="down"))),
    )
    with TestClient(server.app) as c:
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 502
    assert r.json()["error"] == "upstream"


def test_malformed_json_is_existing_error(monkeypatch):
    monkeypatch.setattr(
        server.ig, "client",
        httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(200, text="not json"))),
    )
    with TestClient(server.app) as c:
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 502
    assert r.json()["error"] == "upstream"


def test_timeout_is_existing_error(monkeypatch):
    def timeout(request):
        raise httpx.ReadTimeout("timeout", request=request)

    monkeypatch.setattr(server.ig, "client", httpx.AsyncClient(transport=httpx.MockTransport(timeout)))
    with TestClient(server.app) as c:
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 502
    assert r.json()["error"] == "network"


def test_profile_statistics_stay_out_of_bio_and_parse_into_stat_fields():
    english = "12,500 Followers, 318 Following, 1,204 Posts - See Instagram photos and videos from Sample (@sample)"
    assert server.extract_og_bio(english) == ""
    assert server.parse_og_stat(english, "Followers") == 12_500
    assert server.parse_og_stat(english, "Following") == 318
    assert server.parse_og_stat(english, "Posts") == 1_204

    arabic = "١٢٬٥٠٠ متابعون، ٣١٨ يتابع، ١٬٢٠٤ منشورات"
    assert server.extract_og_bio(arabic) == ""
    assert server.parse_og_stat(arabic, "Followers") == 12_500
    assert server.parse_og_stat(arabic, "Following") == 318
    assert server.parse_og_stat(arabic, "Posts") == 1_204
    assert server.parse_og_stat("١٢٫٥ ألف متابعون", "Followers") == 12_500
    assert server.parse_og_stat("12.5 ألف متابعون", "Followers") == 12_500
    assert server.extract_user_bio({"biography": english}) == ""
    packed = server.pack_profile({"follower_count": 12_500, "following_count": 318, "media_count": 1_204, "biography": english})
    assert (packed["followers"], packed["following"], packed["post_count"]) == (12_500, 318, 1_204)
    assert packed["bio"] == ""
    sparse = {"username": "sample", "full_name": "Sample", "id": "123"}
    server.merge_profile_user(sparse, {
        "biography": "A real bio",
        "follower_count": 12_500,
        "following_count": 318,
        "media_count": 1_204,
    })
    merged = server.pack_profile(sparse)
    assert (merged["followers"], merged["following"], merged["post_count"]) == (12_500, 318, 1_204)
    assert merged["bio"] == "A real bio"
    # A single quoted stat can slip past the full description's outer text.
    quoted_stat = '1,500 Followers on Instagram: "1,500 Followers"'
    assert server.extract_og_bio(quoted_stat) == ""
    assert server.extract_og_bio('A real bio on Instagram: "Designer and traveler"') == "Designer and traveler"
    with_counts = '12,500 Followers, 318 Following, 1,204 Posts on Instagram: "Designer and traveler"'
    assert server.extract_og_bio(with_counts) == "Designer and traveler"


def test_sparse_profile_data_uses_html_to_fill_missing_bio_and_counts(monkeypatch):
    calls = []

    async def web_profile(username):
        return {"username": username, "full_name": "Sample", "id": "123", "biography": "Profile bio"}

    async def profile_from_html(username):
        calls.append(username)
        return {
            "username": username,
            "full_name": "Sample",
            "id": "123",
            "biography": "Designer and traveler",
            "follower_count": 12_500,
            "following_count": 318,
            "media_count": 1_204,
        }

    monkeypatch.setattr(server.ig, "web_profile", web_profile)
    monkeypatch.setattr(server.ig, "profile_from_html", profile_from_html)
    import asyncio
    result = asyncio.run(server.ig.profile("sample"))
    packed = server.pack_profile(result)
    assert calls == ["sample"]
    assert packed["bio"] == "Profile bio"
    assert (packed["followers"], packed["following"], packed["post_count"]) == (12_500, 318, 1_204)


PROFILE_PAGE_HTML = """
<meta property="og:image" content="https://scontent.cdninstagram.com/v/x.jpg?stp=dst-jpg_s150x150_tt6&amp;_nc_cat=103" />
<meta property="og:title" content="Youssef Mansouri &#x1fabd; (&#064;rg.fj) &#x2022; Instagram photos and videos" />
<meta property="og:description" content="13K Followers, 836 Following, 3 Posts - See Instagram photos and videos from Youssef Mansouri &#x1fabd; (&#064;rg.fj)" />
<meta content="13K Followers, 836 Following, 3 Posts - Youssef Mansouri &#x1fabd; (&#064;rg.fj) on Instagram: &quot;&#x200e;&#x64a;&#x627;&#x631;&#x628; &#x62a;&#x648;&#x644;&#x646;&#x64a; &#x628;&#x644;&#x637;&#x641;&#x643; &#x1f331;.&#x200e;&quot;" name="description" />
<script>{"xig_user_by_username":{"pk":"223487018","username":"rg.fj","profile_pic_url":"https://scontent.cdninstagram.com/v/y.jpg?stp=dst-jpg_s150x150_tt6&_nc_cat=103","is_private":false,"biography":"\u064a\u0627\u0631\u0628 \u062a\u0648\u0644\u0646\u064a \u0628\u0644\u0637\u0641\u0643 \ud83c\udf31.\nPsychologie & Programmer.","full_name":"Youssef Mansouri \ud83e\udebd","is_verified":false,"bio_links":[{"link_id":"775762398930913","link_type":"external","title":"\u0635\u0627\u0631\u062d\u0646\u064a \ud83c\udf31.","url":"https:\/\/24217449247540.sarhne.com"}],"follower_count":12671,"following_count":784,"all_media_count":null,"id":"17841401890543491"}}</script>
<script>{"__typename":"XIGPolarisImageMedia","pk":"3713025789877856400","code":"DOHUUiPiKiQ","display_uri":"https:\/\/scontent.cdninstagram.com\/v\/p1.jpg","media_type":1,"product_type":"feed"}</script>
<script>{"__typename":"XIGPolarisVideoMedia","pk":"2","code":"DW_tRoCCLAW","display_uri":"https:\/\/scontent.cdninstagram.com\/v\/p3.jpg","media_type":2,"product_type":"clips"}</script>
"""


def test_arabic_profile_description_keeps_counts_out_of_the_bio():
    """The exact description Instagram served for rg.fj: counts first, bio never."""
    desc = (
        "13K \u0645\u0646 \u0627\u0644\u0645\u062a\u0627\u0628\u0639\u064a\u0646\u060c "
        "\u0645\u062a\u0627\u0628\u0639\u0629 836\u060c 3 \u0645\u0646 \u0627\u0644\u0645\u0646\u0634\u0648\u0631\u0627\u062a"
        " - \u064a\u0645\u0643\u0646\u0643 \u0645\u0634\u0627\u0647\u062f\u0629 \u0627\u0644\u0635\u0648\u0631 "
        "\u0648\u0645\u0642\u0627\u0637\u0639 \u0627\u0644\u0641\u064a\u062f\u064a\u0648 \u0645\u0646 "
        "Youssef Mansouri (rg.fj@) \u0639\u0644\u0649 Instagram"
    )
    assert server.extract_og_bio(desc) == ""
    assert server.parse_og_stat(desc, "Followers") == 13_000
    assert server.parse_og_stat(desc, "Following") == 836
    assert server.parse_og_stat(desc, "Posts") == 3
    assert server.parse_og_stat("12.5 \u0623\u0644\u0641 \u0645\u062a\u0627\u0628\u0639", "Followers") == 12_500
    assert server.parse_og_stat("1.2M followers", "Followers") == 1_200_000
    assert server.parse_og_stat("836 following", "Following") == 836


def test_profile_page_object_carries_identity_bio_links_and_posts():
    embedded = server.extract_page_profile(PROFILE_PAGE_HTML)
    assert embedded["pk"] == "223487018"
    assert embedded["username"] == "rg.fj"
    assert embedded["biography"].startswith("\u064a\u0627\u0631\u0628")
    assert embedded["is_verified"] is False and embedded["is_private"] is False
    assert (embedded["follower_count"], embedded["following_count"]) == (12_671, 784)
    assert embedded["bio_links"] == [
        {"title": "\u0635\u0627\u0631\u062d\u0646\u064a \U0001F331.", "url": "https://24217449247540.sarhne.com"}
    ]
    # Emoji arrive as surrogate pairs in the page JSON and must survive as one character.
    assert "\U0001FABD" in embedded["full_name"]
    posts = server.extract_page_posts(PROFILE_PAGE_HTML)
    assert [item["shortcode"] for item in posts] == ["DOHUUiPiKiQ", "DW_tRoCCLAW"]
    assert [item["kind"] for item in posts] == ["photo", "reel"]
    packed = server.pack_profile({
        **{key: embedded[key] for key in ("username", "full_name", "biography", "is_private", "is_verified", "bio_links")},
        "profile_pic_url_hd": embedded["profile_pic_url"],
        "follower_count": embedded["follower_count"],
        "following_count": embedded["following_count"],
        # The page omits the post count; the og description has it.
        "media_count": server.parse_og_stat(
            "13K Followers, 836 Following, 3 Posts - See Instagram photos and videos from Youssef Mansouri (@rg.fj)",
            "Posts",
        ),
        "id": embedded["pk"],
        "pk": embedded["pk"],
        "_page_posts": posts,
    })
    assert packed["post_count"] == 3
    assert packed["bio"].startswith("\u064a\u0627\u0631\u0628")
    assert "https://24217449247540.sarhne.com" not in packed["bio"]
    assert packed["bio_links"][0]["url"] == "https://24217449247540.sarhne.com"
    assert packed["verified"] is False and packed["private"] is False
    assert packed["user_id"] == "223487018"
    assert len(packed["posts"]) == 2


LOGIN_WALL_HTML = '<html><head><title>Login</title></head><body>Create an account or log in to Instagram <a href="/accounts/login/?next=/x/">login</a></body></html>'


class FakePage:
    def __init__(self, status_code, text):
        self.status_code = status_code
        self.text = text


def test_mobile_page_survives_a_desktop_login_wall(monkeypatch):
    """The mobile page answered before; a failed desktop attempt must not replace it."""
    async def fake_get(url, headers=None, **kwargs):
        agent = (headers or {}).get("User-Agent", "")
        if agent == server.DESKTOP_UA:
            return FakePage(200, LOGIN_WALL_HTML)
        return FakePage(200, PROFILE_PAGE_HTML)

    monkeypatch.setattr(server.ig.client, "get", fake_get)
    user = asyncio.run(server.ig.profile_from_html("rg.fj"))
    assert user["username"] == "rg.fj"
    assert user["follower_count"] == 12_671
    assert user["media_count"] == 3
    assert user["biography"].startswith("\u064a\u0627\u0631\u0628")


def test_a_login_wall_is_reported_as_blocked_not_missing(monkeypatch):
    async def fake_get(url, headers=None, **kwargs):
        return FakePage(200, LOGIN_WALL_HTML)

    monkeypatch.setattr(server.ig.client, "get", fake_get)
    with pytest.raises(server.HTTPException) as excinfo:
        asyncio.run(server.ig.profile_from_html("cristiano"))
    assert excinfo.value.status_code == 404
    assert excinfo.value.detail == "blocked"


def test_no_old_resolve_references_remain():
    # Split literals so this guard itself does not reintroduce the forbidden strings.
    forbidden = (
        "graphql/" + "query", "api/" + "graphql", "/" + "embed/", "/api/v1/" + "media/",
        "27128499623469" + "141", "27130156389949" + "648", "10015901848480" + "474", "og:" + "video",
    )
    # 1.95 reads the profile embed for account metadata only (no media URL is
    # taken from it), so the embed path is allowed in the profile-lookup source
    # and in the README that documents it. It stays forbidden everywhere else:
    # no resolver may ever fetch media from the embed page again.
    profile_metadata_only = {
        Path("README.md"),
        Path("app/src/main/java/com/nada/app/IgProfileLookup.kt"),
    }
    hits = []
    for path in ROOT.rglob("*"):
        if not path.is_file() or ".git" in path.parts or "__pycache__" in path.parts or path.name == "nada.jks":
            continue
        try:
            text = path.read_text(errors="ignore")
        except OSError:
            continue
        for token in forbidden:
            if token == "/" + "embed/" and path.relative_to(ROOT) in profile_metadata_only:
                continue
            if token in text:
                hits.append(f"{path.relative_to(ROOT)}: {token}")
    assert hits == []


def test_version_manifest_matches_app_and_stable_asset():
    manifest = json.loads((ROOT / "version.json").read_text())
    gradle = (ROOT / "app/build.gradle.kts").read_text()
    # Derive from Gradle so a release bump does not need a test edit.
    name = re.search(r'versionName = "([^"]+)"', gradle).group(1)
    code = int(re.search(r"versionCode = (\d+)", gradle).group(1))
    assert manifest["version"] == name
    assert manifest["versionCode"] == code
    assert f'versionName = "{name}"' in gradle
    assert f"versionCode = {code}" in gradle
    assert manifest["apkUrl"] == "https://github.com/f0uri/nada/releases/latest/download/nada-debug.apk"
    assert manifest["changelog"]


def test_media_secret_has_no_fallback_and_fails_closed(monkeypatch):
    """A signing key in the repository is a public key; there is no default."""
    source = Path(server.__file__).read_text(encoding="utf-8")
    assert "_FALLBACK_SECRET" not in source
    assert "0x6e, 0x34, 0x64" not in source
    assert source.count("NADA_MEDIA_SECRET") >= 2
    monkeypatch.delenv("NADA_MEDIA_SECRET", raising=False)
    with pytest.raises(RuntimeError) as excinfo:
        server.media_secret()
    assert "NADA_MEDIA_SECRET" in str(excinfo.value)
    with pytest.raises(RuntimeError):
        server.sign_url("https://scontent.cdninstagram.com/v/example.jpg")
    monkeypatch.setenv("NADA_MEDIA_SECRET", "unit-test-only-not-a-real-key")
    token = server.sign_url("https://scontent.cdninstagram.com/v/example.jpg")
    assert server.unsign_url(token) == "https://scontent.cdninstagram.com/v/example.jpg"


def test_the_faster_resolver_wins_and_the_other_is_cancelled(monkeypatch):
    """1.91: both resolvers start together; the first usable answer wins."""
    import time

    async def handler(request: httpx.Request) -> httpx.Response:
        if str(request.url) == server.LISTNR_ENDPOINT:
            await asyncio.sleep(6)
            return httpx.Response(200, json={"url": VIDEO, "data": {"thumb": THUMB}})
        await asyncio.sleep(0.05)
        return httpx.Response(200, json={"formats": [
            {"type": "video", "url": VIDEO, "height": 720},
        ]})

    monkeypatch.setattr(server.ig, "client", httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    with TestClient(server.app) as c:
        started = time.monotonic()
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
        elapsed = time.monotonic() - started
    assert r.status_code == 200
    body = r.json()
    assert body["resolver"] == "quicksave"
    assert body["elapsed_ms"] < 1500
    assert elapsed < 2.0, elapsed


def test_both_resolvers_failing_keeps_the_listnr_cause(monkeypatch):
    async def handler(request: httpx.Request) -> httpx.Response:
        if str(request.url) == server.LISTNR_ENDPOINT:
            return httpx.Response(400, json={"success": False, "message": "No video found in response"})
        await asyncio.sleep(0.05)
        return httpx.Response(500, json={"error": "boom"})

    monkeypatch.setattr(server.ig, "client", httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    with TestClient(server.app) as c:
        r = c.post("/api/resolve", json={"url": "https://www.instagram.com/reel/DeuaqiVAi_6/"})
    assert r.status_code == 502
    assert r.json()["error"] == "upstream"
