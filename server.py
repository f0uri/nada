"""Nada — a calm Instagram media saver."""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import os
import re
import time
from collections import defaultdict
from pathlib import Path
from typing import Any
from urllib.parse import quote, urljoin, urlparse

import httpx
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

ROOT = Path(__file__).resolve().parent
STATIC = ROOT / "static"
NADA_API_KEY = (os.environ.get("NADA_API_KEY") or "").strip()


def media_secret() -> bytes:
    """The HMAC key for media tokens.

    There is deliberately no default: a key committed to the repository is a
    public key. Without NADA_MEDIA_SECRET the server refuses to sign or verify
    anything rather than fall back to a value anyone can read.
    """
    value = (os.environ.get("NADA_MEDIA_SECRET") or "").strip()
    if not value:
        raise RuntimeError(
            "NADA_MEDIA_SECRET is not set. Refusing to sign or verify media URLs "
            "without it: set the environment variable before starting the server."
        )
    return value.encode()
TOKEN_TTL = 45 * 60
APP_ID = "936619743392459"
LISTNR_ENDPOINT = "https://bff.listnr.tech/backend/user/getInfoYT"
QUICKSAVE_ENDPOINT = "https://quicksave.my/api/info"
QUICKSAVE_HEADERS = {
    "accept": "*/*",
    "content-type": "application/json",
    "origin": "https://quicksave.my",
    "referer": "https://quicksave.my/",
    "user-agent": "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36",
}
# Both resolvers run together; the first usable answer wins. One slow source
# can no longer hold the whole request.
RESOLVE_BUDGET_SECONDS = 9.0
LISTNR_HEADERS = {
    "accept": "application/json",
    "content-type": "application/json",
    "origin": "https://listnr.ai",
    "referer": "https://listnr.ai/",
    "user-agent": (
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/139.0.0.0 Safari/537.36"
    ),
}
IG_ANDROID_APP_ID = "567067343352427"

UA = (
    "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) "
    "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"
)
IG_MOBILE_UA = (
    "Instagram 192.168.2.5.74 Android (31/12; 420dpi; 1080x2130; "
    "Xiaomi; M2101K6G; alioth; qcom; en_US; 376229147)"
)
# The desktop page carries the profile object (biography, bio links, counts,
# verified, private, posts); the mobile page usually carries meta tags only.
DESKTOP_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

URL_RE = re.compile(
    r"(?:https?://)?(?:www\.|m\.|l\.)?(?:instagram\.com|instagr\.am)"
    r"/(?:[^/?#]+/)?(?:p|tv|reel|reels)/([A-Za-z0-9_-]+)",
    re.I,
)
SHORT_RE = re.compile(r"^[A-Za-z0-9_-]{5,32}$")
SKIP_SEGMENTS = {"p", "tv", "reel", "reels", "videos", "share", "stories", "embed"}
ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

ALLOWED_HOST_PARTS = (
    "cdninstagram.com",
    "fbcdn.net",
    "cdninstagram.net",
    "fbsbx.com",
)
IG_FETCH_HOSTS = {
    "instagram.com",
    "www.instagram.com",
    "l.instagram.com",
    "i.instagram.com",
    "instagr.am",
    "www.instagr.am",
}

_rate: dict[str, list[float]] = defaultdict(list)


class ResolveIn(BaseModel):
    url: str = Field(min_length=4, max_length=500)


class ProfileIn(BaseModel):
    username: str = Field(min_length=1, max_length=80)


USER_RE = re.compile(r"^[A-Za-z0-9._]{1,30}$")
USER_URL_RE = re.compile(
    r"(?:https?://)?(?:www\.|m\.|l\.)?(?:instagram\.com|instagr\.am)/([A-Za-z0-9._]+)/?",
    re.I,
)
RESERVED = {
    "p", "reel", "reels", "tv", "stories", "explore", "accounts", "about",
    "legal", "developer", "directory", "privacy", "terms", "lite", "share", "s",
}


class InstagramSession:
    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._csrf = ""
        self._lsd = ""
        self._csrf_at = 0.0
        self.client = httpx.AsyncClient(
            timeout=httpx.Timeout(10.0, connect=5.0),
            follow_redirects=True,
            headers={
                "User-Agent": UA,
                "Accept-Language": "ar,en-US;q=0.8,en;q=0.6",
                "Accept": "*/*",
            },
        )

    async def ensure(self) -> str:
        async with self._lock:
            if self._csrf and time.time() - self._csrf_at < 25 * 60:
                return self._csrf
            r = await self.client.get("https://www.instagram.com/")
            r.raise_for_status()
            csrf = r.cookies.get("csrftoken") or ""
            if not csrf:
                m = re.search(r'"csrf_token":"([^"]+)"', r.text)
                csrf = m.group(1) if m else ""
            if not csrf:
                raise RuntimeError("csrf")
            eq = re.search(r'<script[^>]*id="__eqmc"[^>]*>(\{.+?\})</script>', r.text)
            lsd = ""
            if eq:
                try:
                    lsd = str((json.loads(eq.group(1)) or {}).get("l") or "")
                except Exception:
                    lsd = ""
            if not lsd:
                m = re.search(r'\["LSD",\[\],\{"token":"([^"]+)"', r.text)
                lsd = m.group(1) if m else ""
            self._csrf = csrf
            self._lsd = lsd
            self._csrf_at = time.time()
            return csrf



    async def profile(self, username: str) -> dict[str, Any]:
        user = await self.web_profile(username)
        if not user:
            user = await self.profile_from_html(username)
        elif (
            not extract_user_bio(user)
            or not user.get("full_name")
            or not (user.get("id") or user.get("pk"))
            or any(
                user.get(field) is None and (user.get(edge) or {}).get("count") is None
                for field, edge in (
                    ("follower_count", "edge_followed_by"),
                    ("following_count", "edge_follow"),
                    ("media_count", "edge_owner_to_timeline_media"),
                )
            )
        ):
            try:
                html_user = await self.profile_from_html(username)
            except HTTPException:
                html_user = None
            if html_user:
                merge_profile_user(user, html_user)
        if not user:
            raise HTTPException(404, "missing")
        return await self.enrich_profile(user)

    async def web_profile(self, username: str) -> dict[str, Any] | None:
        sources = (
            (
                f"https://www.instagram.com/api/v1/users/web_profile_info/?username={quote(username)}",
                False,
            ),
            (
                f"https://i.instagram.com/api/v1/users/web_profile_info/?username={quote(username)}",
                True,
            ),
        )
        for url, mobile in sources:
            data = await self._ig_get(
                url, f"https://www.instagram.com/{username}/", mobile=mobile
            )
            user = ((data or {}).get("data") or {}).get("user") or {}
            if user.get("username"):
                return user
        return None

    async def profile_from_html(self, username: str) -> dict[str, Any]:
        # The mobile page is the source that answers from a phone; the desktop page
        # is optional enrichment that carries the embedded profile object. A failed
        # attempt never replaces a page that did answer.
        best = ""
        best_score = 0
        rate_limited = False
        last_body = ""
        bodies: list[str] = []
        for agent in (UA, DESKTOP_UA):
            try:
                response = await self.client.get(
                    f"https://www.instagram.com/{username}/",
                    headers={"referer": "https://www.instagram.com/", "User-Agent": agent},
                )
            except httpx.HTTPError:
                continue
            if response.status_code == 429:
                rate_limited = True
                continue
            if response.status_code >= 400:
                continue
            body = response.text or ""
            if not body:
                continue
            last_body = body
            score = 3 if extract_page_profile(body) else (
                2 if re.search(r'property="og:title"', body) else 0
            )
            bodies.append(body)
            if score > best_score:
                best_score, best = score, body
            # Only stop early when this page also carries the post grid: the
            # other user-agent page is often the one that has it.
            if best_score >= 3 and extract_page_posts(body):
                break
        if not best:
            if rate_limited:
                raise HTTPException(429, "rate")
            wall = bool(last_body) and (is_login_wall(last_body) or "/accounts/login" in last_body)
            raise HTTPException(404, "blocked" if wall else "missing")
        html = best
        decoded = decode_entities(html)
        embedded = extract_page_profile(html)
        pic = re.search(r'property="og:image" content="([^"]+)"', decoded)
        title = re.search(r'property="og:title" content="([^"]+)"', decoded)
        desc = re.search(r'property="og:description" content="([^"]*)"', decoded)
        meta = re.search(r'name="description" content="([^"]*)"', decoded)
        if not pic and not title and not embedded:
            wall = is_login_wall(html) or "/accounts/login" in html
            raise HTTPException(404, "blocked" if wall else "missing")
        raw_title = decode_entities(title.group(1)) if title else ""
        name = re.sub(r"\s*[•·].*$", "", raw_title)
        name = re.sub(r"\s*\(@?[^)]*\)\s*", "", name)
        name = re.sub(r"Instagram photos and videos", "", name, flags=re.I).strip() or username
        raw_desc = decode_entities(desc.group(1)) if desc else ""
        counts = profile_counts(raw_desc)
        bio = ""
        for candidate in (
            embedded.get("biography"),
            extract_html_bio(html),
        ):
            text = (candidate or "").strip()
            if text and not is_generic_bio(text) and not is_profile_stats_text(text):
                bio = text
                break
        avatar = embedded.get("profile_pic_url") or ""
        if not avatar:
            hd = re.search(r'"profile_pic_url_hd":"((?:\\.|[^"\\])*)"', html)
            avatar = unescape_ig(hd.group(1)) if hd else ""
        if not avatar and pic:
            avatar = decode_entities(pic.group(1))
        uid = embedded.get("pk") or extract_html_user_id(html) or extract_html_user_id(decoded)
        def positive(value: Any) -> int | None:
            try:
                number = int(value)  # type: ignore[arg-type]
            except (TypeError, ValueError):
                return None
            return number if number > 0 else None

        followers = positive(embedded.get("follower_count")) or positive(counts["followers"])
        following = positive(embedded.get("following_count")) or positive(counts["following"])
        media = positive(embedded.get("media_count")) or positive(counts["posts"])
        return {
            "username": embedded.get("username") or username,
            "full_name": embedded.get("full_name") or name,
            "biography": bio,
            "profile_pic_url_hd": avatar,
            "follower_count": followers,
            "following_count": following,
            "media_count": media,
            "id": uid,
            "pk": uid,
            "is_private": embedded.get("is_private"),
            "is_verified": embedded.get("is_verified"),
            "external_url": embedded.get("external_url"),
            "category_name": embedded.get("category_name"),
            "is_business_account": embedded.get("is_business_account"),
            "is_professional_account": embedded.get("is_professional_account"),
            "bio_links": embedded.get("bio_links") or [],
            "_page_posts": merge_page_posts([extract_page_posts(b) for b in bodies] or [extract_page_posts(html)]),
        }


    async def enrich_profile(self, user: dict[str, Any]) -> dict[str, Any]:
        # The bio stays the bio; external links are carried in their own field.
        user["biography"] = extract_user_bio(user)
        return user

    async def listnr_video(self, post_url: str) -> dict[str, Any]:
        """The only reel/post media resolver. No fallback source."""
        try:
            r = await self.client.post(
                LISTNR_ENDPOINT,
                headers=LISTNR_HEADERS,
                json={"url": post_url, "platform": "instagram", "type": "video"},
                timeout=httpx.Timeout(15.0),
            )
        except httpx.HTTPError as exc:
            raise HTTPException(502, "network") from exc
        if r.status_code == 429:
            raise HTTPException(429, "rate")
        if r.status_code != 200:
            raise HTTPException(502, "upstream")
        try:
            payload = r.json()
        except Exception as exc:
            raise HTTPException(502, "upstream") from exc
        if not isinstance(payload, dict):
            raise HTTPException(502, "upstream")
        url = payload.get("url")
        if not isinstance(url, str) or not url.strip():
            raise HTTPException(404, "empty")
        data = payload.get("data")
        thumb = data.get("thumb") if isinstance(data, dict) else None
        return {
            "url": url.strip(),
            "thumb": thumb.strip() if isinstance(thumb, str) else "",
        }

    async def quicksave_video(self, post_url: str) -> dict[str, Any]:
        """Second resolver, raced against listnr. Same shape, same checks."""
        try:
            r = await self.client.post(
                QUICKSAVE_ENDPOINT,
                headers=QUICKSAVE_HEADERS,
                json={"url": post_url},
                timeout=httpx.Timeout(RESOLVE_BUDGET_SECONDS),
            )
        except httpx.HTTPError as exc:
            raise HTTPException(502, "network") from exc
        if r.status_code in (429, 403):
            raise HTTPException(429, "rate")
        if r.status_code == 404:
            raise HTTPException(404, "missing")
        if r.status_code != 200:
            raise HTTPException(502, "upstream")
        try:
            payload = r.json()
        except Exception as exc:
            raise HTTPException(502, "upstream") from exc
        formats = payload.get("formats") if isinstance(payload, dict) else None
        if not isinstance(formats, list):
            raise HTTPException(404, "empty")
        best = ""
        best_height = -1
        for item in formats:
            if not isinstance(item, dict):
                continue
            if str(item.get("type") or "").strip().lower() != "video":
                continue
            url = item.get("url")
            if not isinstance(url, str) or not url.strip():
                continue
            try:
                height = int(item.get("height") or 0)
            except (TypeError, ValueError):
                height = 0
            if height > best_height:
                best, best_height = url.strip(), height
        if not best:
            raise HTTPException(404, "empty")
        thumb = ""
        if isinstance(payload, dict):
            raw_thumb = payload.get("thumbnail") or payload.get("thumb")
            thumb = raw_thumb.strip() if isinstance(raw_thumb, str) else ""
        return {"url": best, "thumb": thumb}

    async def resolve_video(self, post_url: str) -> tuple[dict[str, Any], str, int]:
        """Race listnr and quicksave; first usable answer wins, loser cancelled."""
        started = time.monotonic()
        tasks = {
            asyncio.create_task(self.listnr_video(post_url)): "listnr",
            asyncio.create_task(self.quicksave_video(post_url)): "quicksave",
        }
        errors: dict[str, HTTPException] = {}
        pending = set(tasks)
        try:
            while pending:
                left = RESOLVE_BUDGET_SECONDS - (time.monotonic() - started)
                if left <= 0:
                    break
                done, pending = await asyncio.wait(
                    pending, timeout=left, return_when=asyncio.FIRST_COMPLETED
                )
                for task in done:
                    name = tasks[task]
                    if task.cancelled():
                        continue
                    exc = task.exception()
                    if exc is None:
                        elapsed = int((time.monotonic() - started) * 1000)
                        return task.result(), name, elapsed
                    errors[name] = exc if isinstance(exc, HTTPException) else HTTPException(502, "upstream")
        finally:
            for task in tasks:
                if not task.done():
                    task.cancel()
        raise errors.get("listnr") or errors.get("quicksave") or HTTPException(504, "timeout")

    async def _ig_get(self, url: str, referer: str, mobile: bool = False) -> dict[str, Any] | None:
        try:
            csrf = await self.ensure()
        except Exception:
            return None
        r = await self.client.get(
            url,
            headers={
                "User-Agent": IG_MOBILE_UA if mobile else UA,
                "x-ig-app-id": IG_ANDROID_APP_ID if mobile else APP_ID,
                "x-asbd-id": "359341",
                "x-csrftoken": csrf,
                "x-ig-www-claim": "0",
                "x-requested-with": "XMLHttpRequest",
                "referer": referer,
            },
        )
        if r.status_code >= 400:
            return None
        try:
            data = r.json()
        except Exception:
            return None
        return data if isinstance(data, dict) else None




    async def user_posts(self, user: dict[str, Any], cursor: str | None = None) -> tuple[list[dict[str, Any]], str]:
        posts: list[dict[str, Any]] = []
        next_cursor = ""
        user_id = "".join(ch for ch in str(user.get("id") or user.get("pk") or "") if ch.isdigit())[:20]
        if user_id:
            q = f"count=18"
            if cursor:
                q += f"&max_id={quote(cursor[:300])}"
            data = await self._ig_get(
                f"https://www.instagram.com/api/v1/feed/user/{quote(user_id)}/?{q}",
                f"https://www.instagram.com/{user.get('username') or ''}/",
            )
            for node in (data or {}).get("items") or []:
                if isinstance(node, dict):
                    packed = pack_grid_item(node)
                    if packed:
                        posts.append(packed)
            if (data or {}).get("more_available"):
                next_cursor = str((data or {}).get("next_max_id") or "")
        if not posts:
            edges = ((user.get("edge_owner_to_timeline_media") or {}).get("edges")) or []
            for edge in edges:
                node = (edge or {}).get("node") or edge
                if isinstance(node, dict):
                    packed = pack_grid_item(node)
                    if packed:
                        posts.append(packed)
            page = (user.get("edge_owner_to_timeline_media") or {}).get("page_info") or {}
            if page.get("has_next_page"):
                next_cursor = page.get("end_cursor") or ""
        return posts, next_cursor




ig = InstagramSession()
app = FastAPI(title="Nada", docs_url=None, redoc_url=None)


@app.middleware("http")
async def secure_headers(request: Request, call_next):
    response = await call_next(request)
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["X-Frame-Options"] = "DENY"
    response.headers.setdefault(
        "Content-Security-Policy",
        "default-src 'self'; img-src 'self' data:; media-src 'self'; style-src 'self'; "
        "font-src 'self'; script-src 'self'; connect-src 'self'; object-src 'none'; "
        "base-uri 'self'; form-action 'self'; frame-ancestors 'none'",
    )
    return response


def client_ip(request: Request) -> str:
    return (request.client.host if request.client else "0") or "0"


def require_key(request: Request) -> None:
    if not NADA_API_KEY:
        return
    got = request.headers.get("x-nada-key") or ""
    if len(got) != len(NADA_API_KEY) or not hmac.compare_digest(got.encode(), NADA_API_KEY.encode()):
        raise HTTPException(401, "auth")


def hit_rate(ip: str, limit: int = 24, window: float = 60.0) -> None:
    now = time.time()
    if len(_rate) > 4096:
        stale = [k for k, v in list(_rate.items()) if not v or now - v[-1] >= window]
        for key in stale[:2048]:
            _rate.pop(key, None)
    bucket = [t for t in _rate[ip] if now - t < window]
    if len(bucket) >= limit:
        raise HTTPException(429, "rate")
    bucket.append(now)
    _rate[ip] = bucket


def _safe_chr(n: int) -> str:
    if n < 0 or n > 0x10FFFF or 0xD800 <= n <= 0xDFFF:
        return ""
    return chr(n)


def decode_entities(value: str) -> str:
    text = (
        (value or "")
        .replace("&amp;", "&")
        .replace("&quot;", '"')
        .replace("&#039;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#x2022;", "•")
        .replace("&#8226;", "•")
        .replace("&bull;", "•")
    )
    text = re.sub(r"&#(\d+);", lambda m: _safe_chr(int(m.group(1))), text)
    text = re.sub(r"&#x([0-9a-fA-F]+);", lambda m: _safe_chr(int(m.group(1), 16)), text)
    return text


GENERIC_BIO_RE = re.compile(
    r"^(See Instagram photos and videos|Create an account or log in"
    r"|يمكنك مشاهدة الصور ومقاطع الفيديو|شاهد الصور ومقاطع الفيديو"
    r"|Regardez des photos et vidéos|Voir les photos et vidéos|Mira fotos y videos)\b",
    re.I,
)

# Count labels as Instagram writes them. Arabic uses "متابع" for followers and
# "متابعة" for following, and prints the number either before the label
# ("13K من المتابعين") or after it ("متابعة 836").
COUNT_NUM = r"[0-9٠-٩][0-9٠-٩.,٬٫]*(?:\s*(?:[KMB]|ألف|آلاف|مليون|مليار))?"
COUNT_LABELS = {
    "followers": r"(?:followers?|متابع(?:ون|ين|ات)?|المتابع(?:ون|ين|ات)?|abonnés?|seguidores)",
    "following": r"(?:following|يتابع(?:ون)?|أتابع|متابعة|abonnements?|seguidos)",
    "posts": r"(?:posts?|منشور(?:ات)?|المنشور(?:ات)?|publications?|publicaciones)",
}
PROFILE_STAT_RE = re.compile(
    rf"({COUNT_NUM})\s*(?:من\s+)?(?:{COUNT_LABELS['followers']}|{COUNT_LABELS['following']}|{COUNT_LABELS['posts']})",
    re.I,
)
ARABIC_MARKS_RE = re.compile("[\u064b-\u0652\u0670\u200e\u200f\u202a-\u202e]")


def parse_count_value(raw: str) -> int | None:
    text = (raw or "").translate(str.maketrans("٠١٢٣٤٥٦٧٨٩٬٫", "0123456789,."))
    text = text.replace(",", "").replace(" ", "").upper()
    match = re.match(r"^([\d.]+)([KMB]|ألف|آلاف|مليون|مليار)?$", text)
    if not match:
        return None
    try:
        base = float(match.group(1))
    except ValueError:
        return None
    mul = {
        "K": 1_000, "ألف": 1_000, "آلاف": 1_000,
        "M": 1_000_000, "مليون": 1_000_000,
        "B": 1_000_000_000, "مليار": 1_000_000_000,
    }.get(match.group(2) or "", 1)
    return int(round(base * mul))


def profile_counts(text: str) -> dict[str, int | None]:
    """posts/followers/following from a profile description, number before or after the label."""
    flat = ARABIC_MARKS_RE.sub("", text or "")
    out: dict[str, int | None] = {}
    for kind, labels in COUNT_LABELS.items():
        value = None
        before = re.search(rf"(?<![0-9٠-٩])({COUNT_NUM})\s*(?:من\s+)?{labels}", flat, re.I)
        if before:
            value = parse_count_value(before.group(1))
        else:
            after = re.search(rf"{labels}\s*[:：]?\s*({COUNT_NUM})", flat, re.I)
            if after:
                value = parse_count_value(after.group(1))
        out[kind] = value
    return out
INSTAGRAM_QUOTE_RE = re.compile(r"on Instagram:\s*[\"“](.*)[\"”]\s*$", re.I | re.S)
POSTS_TAIL_RE = re.compile(r"Posts\s*[-–—]\s*(.+)$", re.I | re.S)
LOGIN_SLOGAN = "create an account or log in to instagram"


def unescape_ig(value: str) -> str:
    text = value or ""
    if not text:
        return ""
    try:
        parsed = json.loads(f'"{text}"')
        if isinstance(parsed, str):
            text = parsed
    except Exception:
        text = (
            text.replace("\\n", "\n")
            .replace("\\/", "/")
            .replace('\\"', '"')
            .replace("\\u0026", "&")
        )
        text = re.sub(
            r"\\u([0-9a-fA-F]{4})",
            lambda m: chr(int(m.group(1), 16)),
            text,
        )
    return _join_surrogates(decode_entities(text).strip())


def _join_surrogates(text: str) -> str:
    """Emoji arrive as \\ud83c\\udf31 pairs; join them so UTF-8 can carry them."""
    if not any("\ud800" <= char <= "\udfff" for char in text):
        return text
    try:
        return text.encode("utf-16", "surrogatepass").decode("utf-16")
    except UnicodeError:
        return text


def is_generic_bio(text: str) -> bool:
    value = (text or "").strip()
    if not value:
        return True
    if GENERIC_BIO_RE.search(value):
        return True
    return LOGIN_SLOGAN in value.lower()


def is_profile_stats_text(text: str) -> bool:
    found = [kind for kind, value in profile_counts(text).items() if value is not None]
    if len(found) >= 2:
        return True
    residue = PROFILE_STAT_RE.sub("", text or "").strip(" ,،·|-–")
    return len(found) == 1 and not residue


def is_login_wall(html: str) -> bool:
    low = (html or "").lower()
    return LOGIN_SLOGAN in low or (
        "/accounts/login" in low and "profile_pic_url_hd" not in low and '"biography"' not in low
    )


def extract_user_bio(user: dict[str, Any]) -> str:
    raw = user.get("biography")
    if isinstance(raw, dict):
        raw = raw.get("text") or raw.get("sensitive_string_value") or raw.get("raw_text") or ""
    bio = unescape_ig(raw if isinstance(raw, str) else "")
    if bio and not is_generic_bio(bio) and not is_profile_stats_text(bio):
        return bio
    nested = user.get("biography_with_entities")
    if isinstance(nested, dict):
        bio = unescape_ig(str(nested.get("raw_text") or ""))
        if bio and not is_generic_bio(bio) and not is_profile_stats_text(bio):
            return bio
    return ""


def collect_bio_links(user: dict[str, Any]) -> list[str]:
    out: list[str] = []
    seen: set[str] = set()
    ext = str(user.get("external_url") or "").strip()
    if ext:
        seen.add(ext)
        out.append(ext)
    links = user.get("bio_links") or []
    if isinstance(links, list):
        for link in links:
            if not isinstance(link, dict):
                continue
            url = str(link.get("url") or "").strip()
            title = str(link.get("title") or "").strip()
            if not url or url in seen:
                continue
            seen.add(url)
            if title and title.lower() not in url.lower():
                out.append(f"{title}\n{url}")
            else:
                out.append(url)
    return out


def compose_profile_bio(user: dict[str, Any]) -> str:
    bio = extract_user_bio(user)
    extras = [item for item in collect_bio_links(user) if item and item not in bio]
    if extras:
        return f"{bio}\n{chr(10).join(extras)}".strip() if bio else "\n".join(extras)
    return bio


def extract_og_bio(desc: str) -> str:
    text = decode_entities(desc or "").strip()
    if not text:
        return ""
    body = text
    parts = re.split(r"\s+[-–—]\s+", text, maxsplit=1)
    if len(parts) == 2 and any(value is not None for value in profile_counts(parts[0]).values()):
        # "13K Followers, 836 Following, 3 Posts - <the rest>"
        body = parts[1].strip()
    quoted = INSTAGRAM_QUOTE_RE.search(body)
    if quoted:
        inner = decode_entities(quoted.group(1)).strip().strip("\u200e\u200f")
        return "" if is_generic_bio(inner) or is_profile_stats_text(inner) else inner
    if is_generic_bio(body) or is_profile_stats_text(body):
        return ""
    if re.match(r".+\(@?[\w.]+\)\s*(on|على)\s+Instagram$", body, re.I):
        return ""
    if is_profile_stats_text(text):
        return ""
    tail = POSTS_TAIL_RE.search(text)
    if tail:
        piece = tail.group(1).strip()
        quoted = INSTAGRAM_QUOTE_RE.search(piece)
        if quoted:
            inner = decode_entities(quoted.group(1)).strip()
            return "" if is_generic_bio(inner) or is_profile_stats_text(inner) else inner
        if is_generic_bio(piece) or is_profile_stats_text(piece) or re.match(r".+\(@[\w.]+\)\s*$", piece):
            return ""
        return piece
    return "" if is_generic_bio(text) else text


def extract_html_bio(html: str) -> str:
    for pat in (
        r'"biography":"((?:\\.|[^"\\])*)"',
        r'"raw_text":"((?:\\.|[^"\\])*)"',
    ):
        for match in re.finditer(pat, html or ""):
            bio = unescape_ig(match.group(1))
            if bio and not is_generic_bio(bio) and not is_profile_stats_text(bio):
                return bio
    # No meta/description fallback: Instagram's share sentence is never a bio.
    return ""


def extract_html_user_id(html: str) -> str:
    for pat in (
        r'"profile_id":"(\d+)"',
        r'"logging_page_id":"profilePage_(\d+)"',
        r"profilePage_(\d+)",
        r'"user_id"\s*:\s*"(\d+)"',
        r'"pk":"(\d{5,})"',
        r'"id":"(\d{5,})","username"',
        r'"username":"[^"]{1,30}","id":"(\d{5,})"',
        r"instagram://user\?username=[^&\"]+&user_id=(\d+)",
    ):
        match = re.search(pat, html or "")
        if match:
            return match.group(1)
    return ""


def _json_str(html: str, key: str) -> str | None:
    match = re.search(rf'"{key}":"((?:\\.|[^"\\])*)"', html or "")
    if not match:
        return None
    return unescape_ig(match.group(1)) or None


def _json_num(html: str, key: str) -> int | None:
    match = re.search(rf'"{key}":(\d+)', html or "")
    return int(match.group(1)) if match else None


def _json_bool(html: str, key: str) -> bool | None:
    match = re.search(rf'"{key}":(true|false)', html or "")
    return None if not match else match.group(1) == "true"


def extract_page_profile(html: str) -> dict[str, Any]:
    """The profile object Instagram embeds in the logged-out profile page."""
    source = html or ""
    if '"biography"' not in source and '"full_name"' not in source:
        return {}
    links: list[dict[str, str]] = []
    block = re.search(r'"bio_links":\[(.*?)\]', source, re.S)
    if block:
        for item in re.finditer(r"\{([^{}]*)\}", block.group(1)):
            body = item.group(1)
            url = re.search(r'"url":"((?:\\.|[^"\\])*)"', body)
            title = re.search(r'"title":"((?:\\.|[^"\\])*)"', body)
            clean = unescape_ig(url.group(1)) if url else ""
            if clean.startswith("http"):
                links.append({"title": unescape_ig(title.group(1)) if title else "", "url": clean})
    return {
        "username": _json_str(source, "username"),
        "full_name": _json_str(source, "full_name"),
        "biography": _json_str(source, "biography"),
        "profile_pic_url": _json_str(source, "profile_pic_url"),
        "is_private": _json_bool(source, "is_private"),
        "is_verified": _json_bool(source, "is_verified"),
        "follower_count": _json_num(source, "follower_count"),
        "following_count": _json_num(source, "following_count"),
        "media_count": _json_num(source, "media_count") or _json_num(source, "all_media_count"),
        "external_url": _json_str(source, "external_url"),
        "category_name": _json_str(source, "category_name"),
        "is_business_account": _json_bool(source, "is_business_account"),
        "is_professional_account": _json_bool(source, "is_professional_account"),
        "bio_links": links,
        "pk": _json_str(source, "pk") or _json_str(source, "id"),
    }


POST_NODE_RE = r'"__typename":"(?:XIGPolaris|GraphImage|GraphVideo|GraphSidecar)'


def extract_page_posts(html: str) -> list[dict[str, Any]]:
    """Grid items from the posts Instagram preloads on the profile page.

    Two shapes are read: the Relay preload (XIGPolaris*) used by the logged-out
    desktop page and the older Graph* edges. Each item carries its cover, its
    kind, the caption and how many files the post has, so the grid can open a
    post without a second request.
    """
    source = html or ""
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for chunk in re.split(POST_NODE_RE, source)[1:]:
        code = re.search(r'"code":"([A-Za-z0-9_-]{5,20})"', chunk)
        if not code or re.fullmatch(r"[a-z]{2}_[A-Z]{2}", code.group(1)):
            continue
        shortcode = code.group(1)
        if shortcode in seen:
            continue
        media_type = re.search(r'"media_type":(\d+)', chunk)
        product = re.search(r'"product_type":"([a-z_]+)"', chunk)
        preview = re.search(r'"display_uri":"((?:\\.|[^"\\])*)"', chunk) or re.search(
            r'"display_url":"((?:\\.|[^"\\])*)"', chunk
        )
        caption = re.search(r'"caption":\{"text":"((?:\\.|[^"\\])*)"', chunk)
        files = re.search(r'"carousel_media_count":(\d+)', chunk)
        kind = "photo"
        if (product and product.group(1) == "clips") or (media_type and media_type.group(1) == "2"):
            kind = "reel"
        elif media_type and media_type.group(1) == "8":
            kind = "carousel"
        item = pack_grid_item({"code": shortcode, "media_type": int(media_type.group(1)) if media_type else None,
                               "product_type": product.group(1) if product else ""})
        if item is None:
            continue
        if preview:
            uri = unescape_ig(preview.group(1))
            item["preview"] = sign_url(uri) if host_ok(uri) else None
        item["kind"] = kind
        if caption:
            text = unescape_ig(caption.group(1)).strip()
            if text:
                item["caption"] = text[:400]
        if files:
            item["files"] = int(files.group(1))
        seen.add(shortcode)
        out.append(item)
    return out


def merge_page_posts(groups: list[list[dict[str, Any]]]) -> list[dict[str, Any]]:
    """Union of the posts found on every page variant, first sighting wins."""
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for group in groups:
        for item in group or []:
            code = item.get("shortcode")
            if not code or code in seen:
                continue
            seen.add(code)
            out.append(item)
    return out


def merge_profile_user(user: dict[str, Any], extra: dict[str, Any]) -> None:
    if not extract_user_bio(user):
        bio = extract_user_bio(extra)
        if bio:
            user["biography"] = bio
        if extra.get("biography_with_entities"):
            user["biography_with_entities"] = extra["biography_with_entities"]
    if not user.get("full_name") and extra.get("full_name"):
        user["full_name"] = extra["full_name"]
    if not user.get("username") and extra.get("username"):
        user["username"] = extra["username"]
    hd = extra.get("hd_profile_pic_url_info")
    if isinstance(hd, dict) and hd.get("url") and not user.get("profile_pic_url_hd"):
        user["profile_pic_url_hd"] = hd["url"]
    if extra.get("profile_pic_url") and not user.get("profile_pic_url"):
        user["profile_pic_url"] = extra["profile_pic_url"]
    if extra.get("follower_count") is not None and user.get("follower_count") is None:
        if not ((user.get("edge_followed_by") or {}).get("count") is not None):
            user["follower_count"] = extra["follower_count"]
    if extra.get("following_count") is not None and user.get("following_count") is None:
        if not ((user.get("edge_follow") or {}).get("count") is not None):
            user["following_count"] = extra["following_count"]
    if extra.get("media_count") is not None and user.get("media_count") is None:
        if not ((user.get("edge_owner_to_timeline_media") or {}).get("count") is not None):
            user["media_count"] = extra["media_count"]
    if extra.get("bio_links"):
        user["bio_links"] = extra["bio_links"]
    if extra.get("external_url") and not user.get("external_url"):
        user["external_url"] = extra["external_url"]
    if extra.get("id") and not user.get("id"):
        user["id"] = extra["id"]
    if extra.get("pk") and not user.get("pk"):
        user["pk"] = extra["pk"]


def parse_og_stat(desc: str, label: str) -> int | None:
    kind = {"Followers": "followers", "Following": "following", "Posts": "posts"}.get(label)
    if not kind:
        return None
    return profile_counts(desc).get(kind)


def parse_username(raw: str) -> str:
    text = (raw or "").strip().lstrip("@")
    if "instagram." in text.lower() or "instagr.am" in text.lower():
        found = USER_URL_RE.search(text)
        if found:
            text = found.group(1)
    text = text.strip().strip("/")
    if text.lower() in RESERVED or not USER_RE.fullmatch(text):
        raise HTTPException(400, "user")
    return text


def pack_profile(user: dict[str, Any]) -> dict[str, Any]:
    avatar = user.get("profile_pic_url_hd") or user.get("profile_pic_url") or ""
    if not avatar:
        hd = user.get("hd_profile_pic_url_info")
        if isinstance(hd, dict):
            avatar = hd.get("url") or ""
    if isinstance(avatar, str):
        avatar = avatar.replace("\\u0026", "&")
    followers = (user.get("edge_followed_by") or {}).get("count")
    if followers is None:
        followers = user.get("follower_count")
    following = (user.get("edge_follow") or {}).get("count")
    if following is None:
        following = user.get("following_count")
    posts = (user.get("edge_owner_to_timeline_media") or {}).get("count")
    if posts is None:
        posts = user.get("media_count")
    private = user.get("is_private")
    verified = user.get("is_verified")
    account_type = None
    if user.get("is_business_account"):
        account_type = "business"
    elif user.get("is_professional_account"):
        account_type = "creator"
    raw_type = str(user.get("account_type") or "").lower()
    if raw_type in ("business", "creator", "personal"):
        account_type = raw_type
    category = user.get("category_name") or user.get("business_category_name") or None
    links: list[dict[str, str]] = []
    seen: set[str] = set()
    external = str(user.get("external_url") or "").strip()
    if external:
        seen.add(external)
        links.append({"title": "", "url": external})
    for item in user.get("bio_links") or []:
        if not isinstance(item, dict):
            continue
        url = str(item.get("url") or "").strip()
        if not url or url in seen:
            continue
        seen.add(url)
        links.append({"title": str(item.get("title") or "").strip(), "url": url})
    return {
        "ok": True,
        "username": user.get("username") or "",
        "name": user.get("full_name") or "",
        "bio": extract_user_bio(user),
        "private": None if private is None else bool(private),
        "verified": None if verified is None else bool(verified),
        "account_type": account_type,
        "category": category,
        "bio_links": links,
        "followers": followers,
        "following": following,
        "post_count": posts,
        "avatar": sign_url(avatar) if avatar and host_ok(avatar) else None,
        "stories": [],
        "posts": user.get("_page_posts") or [],
        "user_id": str(user.get("id") or user.get("pk") or ""),
        "cursor": "",
    }


def pack_grid_item(node: dict[str, Any]) -> dict[str, Any] | None:
    shortcode = node.get("code") or node.get("shortcode") or ""
    if not shortcode:
        return None
    media_type = node.get("media_type")
    product = (node.get("product_type") or "").lower()
    is_video = bool(node.get("is_video") or media_type == 2 or node.get("video_versions"))
    kind = "photo"
    if product == "clips" or node.get("__typename") == "GraphVideo" and product == "clips":
        kind = "reel"
    elif media_type == 8 or node.get("__typename") == "GraphSidecar" or node.get("carousel_media"):
        kind = "carousel"
    elif is_video:
        kind = "reel" if product in ("clips", "igtv") else "video"
    preview = ""
    image = best_image(node)
    if image:
        preview = image.get("url") or ""
    preview = preview or node.get("display_url") or node.get("thumbnail_src") or node.get("display_uri") or ""
    if not preview:
        cands = ((node.get("image_versions2") or {}).get("candidates")) or []
        if cands:
            preview = cands[0].get("url") or ""
    if preview and not host_ok(preview):
        preview = ""
    return {
        "shortcode": shortcode,
        "kind": kind,
        "preview": sign_url(preview) if preview else None,
    }


def shortcode_from(url: str) -> str | None:
    path = (urlparse(url).path or "")
    parts = [p for p in path.split("/") if p]
    if any(p.lower() in {"share", "stories"} for p in parts):
        return None
    try:
        type_at = next(i for i, p in enumerate(parts) if p.lower() in {"p", "tv", "reel", "reels"})
    except StopIteration:
        return None
    for part in parts[type_at + 1 :]:
        if part.lower() in SKIP_SEGMENTS:
            continue
        if SHORT_RE.fullmatch(part):
            return part
    return None


def parse_shortcode(raw: str) -> str:
    text = (raw or "").strip()
    if SHORT_RE.fullmatch(text):
        return text
    found = shortcode_from(text) or shortcode_from(tidy_ig_url(text))
    if found:
        return found
    raise HTTPException(400, "url")


def host_ok(url: str) -> bool:
    try:
        parsed = urlparse(url)
        if parsed.scheme != "https":
            return False
        host = (parsed.hostname or "").lower()
    except Exception:
        return False
    if not host or host[0].isdigit() or ":" in host:
        return False
    return any(host == p or host.endswith("." + p) for p in ALLOWED_HOST_PARTS)


def is_ig_fetch_url(url: str) -> bool:
    try:
        parsed = urlparse(url)
    except Exception:
        return False
    if parsed.scheme != "https":
        return False
    host = (parsed.hostname or "").lower()
    if not host or host[0].isdigit() or ":" in host:
        return False
    return host in IG_FETCH_HOSTS


def sign_url(url: str) -> str:
    exp = int(time.time()) + TOKEN_TTL
    msg = f"{exp}.{url}".encode()
    sig = hmac.new(media_secret(), msg, hashlib.sha256).hexdigest()
    blob = json.dumps({"e": exp, "u": url, "s": sig}, separators=(",", ":")).encode()
    return quote(blob.hex(), safe="")


def unsign_url(token: str) -> str:
    try:
        data = json.loads(bytes.fromhex(token))
        url = data["u"]
        exp = int(data["e"])
        sig = data["s"]
    except Exception as exc:
        raise HTTPException(400, "token") from exc
    if exp < time.time():
        raise HTTPException(410, "expired")
    msg = f"{exp}.{url}".encode()
    expect = hmac.new(media_secret(), msg, hashlib.sha256).hexdigest()
    got = str(sig)
    if len(got) != len(expect) or not hmac.compare_digest(got, expect):
        raise HTTPException(400, "token")
    if not host_ok(url):
        raise HTTPException(400, "host")
    return url


def best_image(node: dict[str, Any]) -> dict[str, Any] | None:
    cands = ((node.get("image_versions2") or {}).get("candidates")) or []
    cands = [c for c in cands if c.get("url") and host_ok(c["url"])]
    if not cands and node.get("display_uri") and host_ok(node["display_uri"]):
        return {"url": node["display_uri"], "width": node.get("original_width"), "height": node.get("original_height")}
    if not cands:
        return None
    cands.sort(key=lambda c: int(c.get("width") or 0) * int(c.get("height") or 0), reverse=True)
    return cands[0]


def clean_media_url(raw: str) -> str:
    return decode_entities(raw or "").replace("\\/", "/").replace("\\u0026", "&").strip().strip("\"'")





















def tidy_ig_url(raw: str) -> str:
    text = (raw or "").strip()
    if not text:
        return ""
    found = re.search(
        r"(?:https?://)?(?:www\.)?(?:l\.)?(?:instagram\.com|instagr\.am)/[^\s<>\"'\]\)]+",
        text,
        re.I,
    )
    if not found:
        return text
    url = found.group(0).rstrip(")].,،…>\"'")
    try:
        parsed = urlparse(url)
        host = (parsed.hostname or "").lower()
        if "l.instagram.com" in host:
            from urllib.parse import parse_qs, unquote
            dest = (parse_qs(parsed.query).get("u") or [""])[0]
            if dest:
                return tidy_ig_url(unquote(dest))
        path = re.sub(r"/{2,}", "/", parsed.path or "").rstrip("/")
        low = path.lower()
        if low == "/accounts/login" or low.startswith("/accounts/login/") or low == "/login":
            from urllib.parse import parse_qs, unquote
            nxt = (parse_qs(parsed.query).get("next") or [""])[0]
            if nxt:
                decoded = unquote(nxt)
                if decoded.startswith("http"):
                    nested = decoded
                elif decoded.startswith("/"):
                    nested = f"https://www.instagram.com{decoded}"
                else:
                    nested = f"https://www.instagram.com/{decoded}"
                inner = tidy_ig_url(nested)
                if inner:
                    return inner
        if not path or path == "/":
            return ""
        return f"https://www.instagram.com{path}/"
    except Exception:
        return url.split("?", 1)[0].split("#", 1)[0]


def needs_expand(url: str) -> bool:
    parsed = urlparse(url)
    host = (parsed.hostname or "").lower()
    path = (parsed.path or "").lower()
    return (
        "l.instagram.com" in host
        or "/share" in path
        or path.startswith("/s/")
        or "/accounts/login" in path
        or path == "/login"
        or path.startswith("/login/")
    )










async def expand_share(raw: str) -> str:
    """Expand Instagram share/login wrappers using redirects only."""
    current = tidy_ig_url(raw) or ""
    if not current or not is_ig_fetch_url(current):
        raise HTTPException(400, "url")
    for _ in range(5):
        if shortcode_from(current):
            return current
        if not needs_expand(current):
            return current
        try:
            r = await ig.client.get(current, follow_redirects=False)
        except httpx.HTTPError as exc:
            raise HTTPException(502, "network") from exc
        loc = r.headers.get("location") or ""
        if not loc:
            return current
        current = tidy_ig_url(urljoin(current, loc)) or urljoin(current, loc)
        if not is_ig_fetch_url(current):
            raise HTTPException(400, "url")
    return current


def pack_listnr(
    video: dict[str, Any],
    shortcode: str,
    source: str,
    resolver: str = "listnr",
    elapsed_ms: int = 0,
) -> dict[str, Any]:
    url = video["url"]
    if not host_ok(url):
        raise HTTPException(502, "upstream")
    thumb = video.get("thumb") or ""
    kind = "reel" if "/reel" in source.lower() else "video"
    return {
        "ok": True,
        "shortcode": shortcode,
        "kind": kind,
        "taken_at": None,
        "likes": None,
        "comments": None,
        "caption": "",
        "owner": {"username": "instagram", "name": "", "avatar": None},
        "media": [{
            "id": "1",
            "index": 1,
            "kind": "video",
            "quality": "original",
            "downloadUrl": url,
            "preview": sign_url(thumb) if thumb and host_ok(thumb) else None,
            "file": sign_url(url),
            "ext": "mp4",
        }],
        "source": source,
        "resolver": resolver,
        "elapsed_ms": elapsed_ms,
    }


@app.post("/api/resolve")
async def resolve(payload: ResolveIn, request: Request):
    require_key(request)
    hit_rate(client_ip(request))
    url = await expand_share(payload.url)
    shortcode = parse_shortcode(url)
    video, resolver, elapsed = await ig.resolve_video(f"https://www.instagram.com/reel/{shortcode}/")
    return pack_listnr(video, shortcode, url, resolver=resolver, elapsed_ms=elapsed)


@app.post("/api/profile")
async def profile(payload: ProfileIn, request: Request):
    require_key(request)
    hit_rate(client_ip(request))
    username = parse_username(payload.username)
    try:
        user = await ig.profile(username)
    except HTTPException:
        raise
    except httpx.HTTPError as exc:
        raise HTTPException(502, "network") from exc
    except RuntimeError as exc:
        raise HTTPException(502, "session") from exc
    packed = pack_profile(user)
    if not packed.get("username") and not packed.get("avatar"):
        raise HTTPException(404, "missing")
    packed["stories"] = []
    try:
        grid, cursor = await ig.user_posts(user)
    except Exception:
        grid, cursor = [], ""
    if grid:
        packed["posts"] = grid
        packed["cursor"] = cursor
    return packed


class ProfileMoreIn(BaseModel):
    user_id: str = Field(min_length=1, max_length=20, pattern=r"^\d+$")
    cursor: str = Field(default="", max_length=300)


@app.post("/api/profile/more")
async def profile_more(payload: ProfileMoreIn, request: Request):
    require_key(request)
    hit_rate(client_ip(request))
    try:
        grid, cursor = await ig.user_posts({"id": payload.user_id, "pk": payload.user_id}, payload.cursor or None)
    except HTTPException:
        raise
    except Exception as exc:
        raise HTTPException(502, "network") from exc
    return {"ok": True, "posts": grid, "cursor": cursor}


@app.get("/api/media")
async def media(
    request: Request,
    t: str = Query(min_length=8),
    download: int = 0,
    name: str = "nada",
):
    hit_rate(client_ip(request), limit=40, window=60.0)
    url = unsign_url(t)
    headers = {
        "User-Agent": UA,
        "Referer": "https://www.instagram.com/",
        "Accept": "*/*",
    }
    try:
        upstream = await ig.client.send(
            ig.client.build_request("GET", url, headers=headers),
            stream=True,
            follow_redirects=True,
            timeout=httpx.Timeout(90.0, connect=10.0),
        )
    except httpx.HTTPError as exc:
        raise HTTPException(502, "cdn") from exc
    if upstream.status_code >= 300:
        await upstream.aclose()
        raise HTTPException(502, "cdn")
    try:
        declared = int(upstream.headers.get("content-length") or "0")
    except ValueError:
        declared = 0
    if declared > 100 * 1024 * 1024:
        await upstream.aclose()
        raise HTTPException(413, "size")

    content_type = upstream.headers.get("content-type") or "application/octet-stream"
    if "mp4" in content_type or url.endswith(".mp4"):
        ext = "mp4"
        if "octet" in content_type:
            content_type = "video/mp4"
    elif "jpeg" in content_type or "jpg" in content_type:
        ext = "jpg"
    elif "png" in content_type:
        ext = "png"
    elif "webp" in content_type:
        ext = "webp"
    else:
        ext = "bin"

    safe = re.sub(r"[^A-Za-z0-9._-]+", "_", name).strip("._") or "nada"
    out_headers = {
        "Cache-Control": "private, max-age=300",
        "Content-Type": content_type,
    }
    length = upstream.headers.get("content-length")
    if length:
        out_headers["Content-Length"] = length
    if download:
        out_headers["Content-Disposition"] = f'attachment; filename="{safe}.{ext}"'
    else:
        out_headers["Content-Disposition"] = "inline"

    async def pump():
        sent = 0
        try:
            async for chunk in upstream.aiter_bytes(64 * 1024):
                sent += len(chunk)
                if sent > 100 * 1024 * 1024:
                    break
                yield chunk
        finally:
            await upstream.aclose()

    return StreamingResponse(pump(), headers=out_headers, media_type=content_type)


@app.exception_handler(HTTPException)
async def http_errors(request: Request, exc: HTTPException):
    return JSONResponse({"ok": False, "error": exc.detail}, status_code=exc.status_code)


@app.on_event("startup")
def require_media_secret() -> None:
    """Fail closed at boot when the media signing key is missing."""
    media_secret()


@app.on_event("shutdown")
async def shutdown():
    await ig.client.aclose()


app.mount("/", StaticFiles(directory=STATIC, html=True), name="static")
