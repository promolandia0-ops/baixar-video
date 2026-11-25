#!/usr/bin/env python3
"""Baixar vídeo por link — yt-dlp + fallback HTML (KVS / .mp4 embutido)."""
from __future__ import annotations

import os
import re
import shutil
import tempfile
import time
from html import unescape
from pathlib import Path
from urllib.parse import urljoin, urlparse

import requests
from flask import Flask, Response, jsonify, request, send_file, send_from_directory
from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError

app = Flask(__name__, static_folder="static", static_url_path="")

MAX_URL_LEN = 2048
TMP_ROOT = Path(tempfile.gettempdir()) / "baixar-video"
TMP_ROOT.mkdir(parents=True, exist_ok=True)


def _ffmpeg_path() -> str | None:
    """ffmpeg do sistema ou o que vem no pacote imageio-ffmpeg (o Render não tem ffmpeg instalado)."""
    p = shutil.which("ffmpeg")
    if p:
        return p
    try:
        import imageio_ffmpeg
        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


FFMPEG = _ffmpeg_path()


def _cleanup_tmp(max_age_s: int = 1800) -> None:
    """Apaga arquivos baixados antigos: antes o disco do servidor enchia e tudo dava erro 500."""
    now = time.time()
    for p in TMP_ROOT.glob("*"):
        try:
            if p.is_file() and now - p.stat().st_mtime > max_age_s:
                p.unlink()
        except OSError:
            pass


def _err(e: Exception) -> str:
    """Mensagem de erro nunca vazia (antes vinha só 'Erro no download: ')."""
    msg = str(e).strip().split("\n")[-1][:280]
    return f"{type(e).__name__}: {msg}" if msg else type(e).__name__

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

YDL_BASE = {
    "quiet": True,
    "no_warnings": True,
    "noprogress": True,
    "noplaylist": True,
    "retries": 3,
    "socket_timeout": 30,
    "extractor_args": {"youtube": {"player_client": ["android", "ios", "tv", "web"]}},
}


def _ydl_opts(extra: dict | None = None, data: dict | None = None) -> dict:
    """Opções do yt-dlp, com impersonate Chrome e cookies/UA enviados pelo app."""
    opts = {**YDL_BASE, **(extra or {})}
    headers = dict(opts.get("http_headers") or {})
    if data:
        ua = (data.get("user_agent") or "").strip()
        if ua:
            headers["User-Agent"] = ua
        ref = (data.get("referer") or "").strip()
        if ref:
            headers["Referer"] = ref
        cookies = (data.get("cookies") or "").strip()
        if cookies:
            headers["Cookie"] = cookies
    if headers:
        opts["http_headers"] = headers
    # curl_cffi (já nas dependências): reduz bloqueio de bot no YouTube/X.
    opts.setdefault("impersonate", "chrome")
    if FFMPEG:
        opts.setdefault("ffmpeg_location", FFMPEG)
    return opts


def _extract_info(url: str, opts: dict, download: bool = False):
    """Roda o yt-dlp; se o impersonate falhar, tenta de novo sem ele."""
    try:
        with YoutubeDL(opts) as ydl:
            return ydl.extract_info(url, download=download)
    except Exception:
        if not opts.get("impersonate"):
            raise
        fallback = {k: v for k, v in opts.items() if k != "impersonate"}
        with YoutubeDL(fallback) as ydl:
            return ydl.extract_info(url, download=download)


def _clean_url(raw: str) -> str:
    u = (raw or "").strip()
    if not u:
        raise ValueError("Cole o link do vídeo.")
    if len(u) > MAX_URL_LEN:
        raise ValueError("Link muito longo.")
    if not re.match(r"^https?://", u, re.I):
        u = "https://" + u
    parsed = urlparse(u)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError("Link inválido.")
    return u


def _safe_name(title: str | None, ext: str) -> str:
    base = re.sub(r"[^\w\-. ]+", "", (title or "video"), flags=re.UNICODE).strip() or "video"
    base = base[:80]
    ext = (ext or "mp4").lstrip(".")
    return f"{base}.{ext}"


def _page_title(html: str, fallback: str) -> str:
    m = re.search(r"<title[^>]*>(.*?)</title>", html, re.I | re.S)
    if not m:
        return fallback
    title = re.sub(r"\s+", " ", unescape(m.group(1))).strip()
    title = re.split(r"\s*[|\-–—]\s*", title)[0].strip() or fallback
    return title[:120]


def _score_media(u: str) -> int:
    low = u.lower()
    score = 0
    if "720p" in low or "_720" in low:
        score += 30
    if "1080" in low:
        score += 40
    if "480p" in low or "_480" in low:
        score += 10
    if "preview" in low or "trailer" in low or ".jpg" in low:
        score -= 100
    if "/get_file/" in low:
        score += 20
    if "v-acctoken" in low or "acctoken" in low:
        score += 50  # KVS hotlink token — required to avoid 403
    if low.endswith(".m3u8") or ".m3u8?" in low or ".m3u8/" in low:
        score += 5
    if ".mp4" in low:
        score += 15
    return score



def _parse_media_from_html(page_url: str, html: str) -> dict | None:
    """Parse direct mp4/m3u8 / KVS video_url from HTML."""
    candidates: list[str] = []

    # KVS: "function/0/https://…" vem embaralhado; desembaralha com o license_code (mesmo código do yt-dlp)
    lic = re.search(r"""license_code\s*[:=]\s*['"](\$?\d+)['"]""", html, re.I)
    for m in re.finditer(
        r"""video_(?:alt_)?url\d*\s*[:=]\s*['"]([^'"]+)['"]""",
        html,
        re.I,
    ):
        v = unescape(m.group(1))
        if v.startswith("function/"):
            if not lic:
                continue
            try:
                from yt_dlp.extractor.generic import GenericIE
                v = GenericIE._kvs_get_real_url(v, lic.group(1))
            except Exception:
                continue
        candidates.append(v)

    for m in re.finditer(
        r"""<(?:source|video)[^>]+src=["']([^"']+)["']""",
        html,
        re.I,
    ):
        candidates.append(unescape(m.group(1)))

    for m in re.finditer(
        r"""https?://[^\s"'<>]+?\.(?:mp4|m3u8|webm)/?(?:\?[^\s"'<>]*)?""",
        html,
        re.I,
    ):
        candidates.append(unescape(m.group(0)))

    for m in re.finditer(
        r"""["'](/[^"']*?get_file/[^"']+\.mp4[^"']*)["']""",
        html,
        re.I,
    ):
        candidates.append(unescape(m.group(1)))

    for m in re.finditer(
        r"""['"](/(?:get_file|contents)[^'"]+\.mp4[^'"]*)['"]""",
        html,
        re.I,
    ):
        candidates.append(unescape(m.group(1)))

    for m in re.finditer(
        r"""(?:href|src|content)\s*=\s*['"]([^'"]+?\.(?:mp4|m3u8|webm)(?:\?[^'"]*)?)['"]""",
        html,
        re.I,
    ):
        candidates.append(unescape(m.group(1)))

    abs_urls: list[str] = []
    seen: set[str] = set()
    for c in candidates:
        c = c.strip()
        if not c or c.startswith("data:"):
            continue
        full = urljoin(page_url, c)
        if full in seen:
            continue
        seen.add(full)
        if not re.search(r"\.(mp4|m3u8|webm)(/|\?|$)", full, re.I):
            continue
        abs_urls.append(full)

    if not abs_urls:
        return None

    abs_urls.sort(key=_score_media, reverse=True)
    best = abs_urls[0]
    if _score_media(best) < 0:
        return None

    title = _page_title(html, urlparse(page_url).path.rstrip("/").split("/")[-1] or "video")
    thumb = None
    tm = re.search(
        r"""(?:og:image|twitter:image)["']\s+content=["']([^"']+)["']""",
        html,
        re.I,
    ) or re.search(r"""content=["']([^"']+)["'][^>]+(?:og:image|twitter:image)""", html, re.I)
    if tm:
        thumb = urljoin(page_url, unescape(tm.group(1)))

    return {
        "title": title,
        "url": best,
        "thumbnail": thumb,
        "extractor": "html-fallback",
        "webpage_url": page_url,
        "ext": "mp4" if ".mp4" in best.lower() else ("m3u8" if ".m3u8" in best.lower() else "webm"),
        "candidates": abs_urls[:5],
    }


def _fetch_page(page_url: str, session: requests.Session | None = None) -> tuple[requests.Session, str]:
    s = session or requests.Session()
    s.headers.update(
        {
            "User-Agent": UA,
            "Accept-Language": "pt-BR,pt;q=0.9,en;q=0.8",
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        }
    )
    r = s.get(page_url, timeout=25, allow_redirects=True)
    r.raise_for_status()
    return s, r.text


def _extract_html_media(page_url: str, session: requests.Session | None = None) -> dict | None:
    """Fallback when yt-dlp fails: scrape direct mp4/m3u8 / KVS video_url."""
    try:
        _s, html = _fetch_page(page_url, session)
    except requests.RequestException:
        return None
    return _parse_media_from_html(page_url, html)


@app.get("/")
def index():
    return send_from_directory(app.static_folder, "index.html")


@app.get("/health")
def health():
    return {"ok": True}


@app.post("/api/info")
def api_info():
    data = request.get_json(silent=True) or {}
    try:
        url = _clean_url(data.get("url", ""))
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400

    opts = _ydl_opts({"skip_download": True}, data)
    try:
        info = _extract_info(url, opts, download=False)
        if info and info.get("_type") == "playlist":
            entries = [e for e in (info.get("entries") or []) if e]
            if not entries:
                return jsonify({"ok": False, "error": "Isso parece uma lista, não um vídeo só."}), 422
            info = entries[0]
        try:
            from quality import _max_format
            height, width, size, _preview = _max_format(info)
        except Exception:
            height = int(info.get("height") or 0)
            width = int(info.get("width") or 0)
            size = 0
        return jsonify(
            {
                "ok": True,
                "title": info.get("title") or "Vídeo",
                "duration": info.get("duration"),
                "thumbnail": info.get("thumbnail"),
                "extractor": info.get("extractor_key") or info.get("extractor"),
                "webpage_url": info.get("webpage_url") or url,
                "height": height,
                "width": width,
                "filesize": size,
            }
        )
    except DownloadError as e:
        fb = _extract_html_media(url)
        if fb:
            return jsonify(
                {
                    "ok": True,
                    "title": fb["title"],
                    "duration": None,
                    "thumbnail": fb.get("thumbnail"),
                    "extractor": fb["extractor"],
                    "webpage_url": url,
                }
            )
        msg = str(e).split("\n")[-1][:300]
        return jsonify({"ok": False, "error": f"Não consegui ler esse link. {msg}"}), 422
    except Exception as e:  # noqa: BLE001
        return jsonify({"ok": False, "error": f"Erro: {_err(e)}"}), 500


@app.post("/api/download")
def api_download():
    _cleanup_tmp()
    data = request.get_json(silent=True) or {}
    try:
        url = _clean_url(data.get("url", ""))
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400

    mode = (data.get("mode") or "video").strip().lower()
    if mode not in ("video", "audio"):
        mode = "video"

    want_best = str(data.get("quality") or "").strip().lower() in ("best", "bestmerge", "4k", "max")
    if mode == "video":
        # quality=best: força bestvideo+bestaudio (4K + áudio), em vez de um único arquivo 1080p.
        fmt = "bv*+ba/b/best" if want_best else "b[ext=mp4]/b[ext=webm]/b/best"
    else:
        fmt = "bestaudio/best"

    # 1) yt-dlp direct URL (pula o atalho de um arquivo só quando pediram a melhor qualidade)
    try:
        if want_best and mode == "video":
            raise DownloadError("prefer merge")
        info = _extract_info(url, _ydl_opts({"format": fmt}, data), download=False)
        if info and info.get("_type") == "playlist":
            entries = [e for e in (info.get("entries") or []) if e]
            if not entries:
                return jsonify({"ok": False, "error": "Lista vazia."}), 422
            info = entries[0]
        req = info.get("requested_formats") or []
        if len(req) <= 1:
            direct = info.get("url")
            http_headers = info.get("http_headers") or {}
            needs_headers = bool(http_headers.get("Authorization") or http_headers.get("Cookie"))
            if direct and not info.get("is_live") and not needs_headers and direct.startswith("http"):
                return jsonify(
                    {
                        "ok": True,
                        "method": "redirect",
                        "url": direct,
                        "filename": _safe_name(info.get("title"), info.get("ext") or "mp4"),
                        "title": info.get("title") or "Vídeo",
                    }
                )
    except DownloadError:
        # fall through to HTML / server download
        pass
    except Exception as e:  # noqa: BLE001
        return jsonify({"ok": False, "error": f"Erro: {_err(e)}"}), 500

    # 2) HTML fallback (KVS / embedded mp4) — video mode only
    # Many tube sites bind get_file tokens to IP/cookies, so we PROXY through this server
    # instead of giving the user a direct URL (which returns 403 on their phone).
    if mode == "video":
        fb = _extract_html_media(url)
        if fb and fb.get("url"):
            filename = _safe_name(fb.get("title"), fb.get("ext") or "mp4")
            return jsonify(
                {
                    "ok": True,
                    "method": "proxy",
                    "url": "/api/proxy",
                    "page_url": url,
                    "filename": filename,
                    "title": fb.get("title") or "Vídeo",
                }
            )

    # 3) server-side download/merge
    outtmpl = str(TMP_ROOT / "%(id)s.%(ext)s")
    opts_dl = {
        **YDL_BASE,
        "format": fmt if mode == "audio" else "bv*+ba/b/best",
        "merge_output_format": "mp4",
        "outtmpl": outtmpl,
        "restrictfilenames": True,
    }
    if mode == "audio":
        opts_dl["postprocessors"] = [
            {
                "key": "FFmpegExtractAudio",
                "preferredcodec": "mp3",
                "preferredquality": "192",
            }
        ]

    try:
        with YoutubeDL(_ydl_opts(opts_dl, data)) as ydl:
            info = ydl.extract_info(url, download=True)
            if info and info.get("_type") == "playlist":
                entries = [e for e in (info.get("entries") or []) if e]
                info = entries[0] if entries else info
            path = Path(ydl.prepare_filename(info))
            if mode == "audio":
                cand = path.with_suffix(".mp3")
                if cand.exists():
                    path = cand
            if not path.exists():
                for p in TMP_ROOT.glob(f"{info.get('id')}.*"):
                    path = p
                    break
            if not path.exists():
                return jsonify({"ok": False, "error": "Download terminou sem arquivo."}), 500
    except DownloadError as e:
        msg = str(e).split("\n")[-1][:300]
        return jsonify(
            {
                "ok": False,
                "error": (
                    "Não consegui baixar esse link. "
                    "Alguns sites protegem o vídeo (login, DRM ou player novo). "
                    f"{msg}"
                ),
            }
        ), 422
    except Exception as e:  # noqa: BLE001
        return jsonify({"ok": False, "error": f"Erro no download: {_err(e)}"}), 500

    filename = _safe_name(info.get("title"), path.suffix.lstrip(".") or "mp4")
    resp = send_file(
        path,
        as_attachment=True,
        download_name=filename,
        mimetype="application/octet-stream",
        max_age=0,
    )
    # apaga o arquivo do servidor assim que terminar de enviar
    resp.call_on_close(lambda p=path: p.unlink(missing_ok=True))
    return resp


@app.post("/api/proxy")
def api_proxy():
    """Stream media using the SAME session/cookies that opened the page (avoids 403)."""
    data = request.get_json(silent=True) or {}
    try:
        page_url = _clean_url(data.get("page_url") or data.get("url") or "")
    except ValueError as e:
        return jsonify({"ok": False, "error": str(e)}), 400

    try:
        session, html = _fetch_page(page_url)
    except requests.RequestException as e:
        return jsonify({"ok": False, "error": f"Não abri a página: {e}"}), 502

    fb = _parse_media_from_html(page_url, html)
    if not fb or not fb.get("url"):
        return jsonify({"ok": False, "error": "Não achei o arquivo de vídeo nessa página."}), 422

    media_url = fb["url"]
    filename = _safe_name(fb.get("title"), fb.get("ext") or "mp4")


    try:
        r = session.get(
            media_url,
            headers={
                "Referer": page_url,
                "Accept": "*/*",
            },
            stream=True,
            timeout=120,
            allow_redirects=True,
        )
    except requests.RequestException as e:
        return jsonify({"ok": False, "error": f"Falha ao buscar o vídeo: {e}"}), 502

    if r.status_code >= 400:
        body = ""
        try:
            body = r.text[:120]
        except Exception:
            pass
        r.close()
        return jsonify(
            {
                "ok": False,
                "error": f"O site de origem recusou o download (HTTP {r.status_code}). {body}".strip(),
            }
        ), 502

    content_type = r.headers.get("Content-Type") or "video/mp4"

    def generate():
        try:
            for chunk in r.iter_content(chunk_size=256 * 1024):
                if chunk:
                    yield chunk
        finally:
            r.close()

    headers = {
        "Content-Disposition": f'attachment; filename="{filename}"',
        "Cache-Control": "no-store",
    }
    cl = r.headers.get("Content-Length")
    if cl:
        headers["Content-Length"] = cl

    return Response(generate(), headers=headers, mimetype=content_type)



@app.post("/api/search")
def api_search():
    """Busca vídeos no YouTube (ytsearch ou busca do canal) e devolve título, url e miniatura."""
    data = request.get_json(silent=True) or {}
    query = (data.get("query") or data.get("q") or "").strip()
    if not query:
        return jsonify({"ok": False, "error": "Digite o nome para buscar."}), 400
    if len(query) > 200:
        return jsonify({"ok": False, "error": "Nome grande demais."}), 400
    page = (data.get("url") or "").strip()

    def is_youtube(u: str) -> bool:
        try:
            h = (urlparse(u if re.match(r"^https?://", u, re.I) else "https://" + u).hostname or "").lower()
        except Exception:
            return False
        return h.endswith("youtube.com") or h.endswith("youtu.be") or h.endswith("youtube-nocookie.com") or h == "youtu.be"

    def yt_target(site: str, q: str) -> str:
        s = site or ""
        from urllib.parse import quote
        enc = quote(q)
        m = re.search(r"youtube\.com/(@[\w.-]+)", s, re.I)
        if m:
            return f"https://www.youtube.com/{m.group(1)}/search?query={enc}"
        m = re.search(r"youtube\.com/channel/([\w-]+)", s, re.I)
        if m:
            return f"https://www.youtube.com/channel/{m.group(1)}/search?query={enc}"
        m = re.search(r"youtube\.com/c/([\w.-]+)", s, re.I)
        if m:
            return f"https://www.youtube.com/c/{m.group(1)}/search?query={enc}"
        m = re.search(r"youtube\.com/user/([\w.-]+)", s, re.I)
        if m:
            return f"https://www.youtube.com/user/{m.group(1)}/search?query={enc}"
        return f"ytsearch20:{q}"

    if page and not is_youtube(page) and not page.lower().startswith("ytsearch"):
        return jsonify({"ok": False, "error": "A busca pelo servidor vale para o YouTube. Nos outros sites o app usa a busca da própria página."}), 422

    target = yt_target(page, query)
    opts = _ydl_opts(
        {
            "skip_download": True,
            "noplaylist": False,
            "extract_flat": "in_playlist",
            "playlistend": 30,
        },
        data,
    )
    try:
        info = _extract_info(target, opts, download=False)
    except DownloadError as e:
        msg = str(e).split("\n")[-1][:300]
        return jsonify({"ok": False, "error": f"Não consegui buscar no YouTube. {msg}"}), 422
    except Exception as e:  # noqa: BLE001
        return jsonify({"ok": False, "error": f"Erro na busca: {e}"}), 500

    if not info:
        return jsonify({"ok": False, "error": "Nenhum resultado."}), 422
    entries = [e for e in (info.get("entries") or []) if e]
    if not entries and info.get("id"):
        entries = [info]
    results = []
    for e in entries:
        vid = e.get("id") or ""
        url = e.get("webpage_url") or e.get("url") or ""
        if url and not url.startswith("http"):
            if re.fullmatch(r"[\w-]{11}", url) or re.fullmatch(r"[\w-]{11}", vid):
                url = f"https://www.youtube.com/watch?v={url if re.fullmatch(r'[\w-]{11}', url) else vid}"
            else:
                continue
        if not url and vid and re.fullmatch(r"[\w-]{11}", vid):
            url = f"https://www.youtube.com/watch?v={vid}"
        if not url:
            continue
        title = e.get("title") or "Vídeo"
        thumb = None
        thumbs = e.get("thumbnails") or []
        if thumbs:
            thumb = thumbs[-1].get("url") or thumbs[0].get("url")
        thumb = thumb or e.get("thumbnail")
        if not thumb and re.search(r"v=([\w-]{11})", url):
            thumb = f"https://i.ytimg.com/vi/{re.search(r'v=([\w-]{11})', url).group(1)}/hqdefault.jpg"
        results.append({"title": title, "url": url, "thumbnail": thumb, "duration": e.get("duration")})
        if len(results) >= 30:
            break
    if not results:
        try:
            from quality import run_search
            qres = run_search(query, page=1, data=data)
        except Exception:
            qres = {}
        if qres.get("ok") and qres.get("results"):
            fallback = []
            for r in qres["results"][:30]:
                u = r.get("url") or ""
                if not u:
                    continue
                fallback.append({
                    "title": r.get("title") or "Vídeo",
                    "url": u,
                    "thumbnail": r.get("thumbnail"),
                    "duration": r.get("duration"),
                })
            if fallback:
                return jsonify({"ok": True, "results": fallback, "title": query, "pending": bool(qres.get("pending"))})
        return jsonify({"ok": False, "error": "Nenhum vídeo encontrado com esse nome."}), 422
    return jsonify({"ok": True, "results": results, "title": info.get("title") or query})




@app.post("/api/quality")
def api_quality():
    """Busca ampla (web + yt-dlp), sem filtro de idade, e sonda a resolução real de cada candidato."""
    data = request.get_json(silent=True) or {}
    query = (data.get("query") or data.get("q") or "").strip()
    url = (data.get("url") or "").strip()
    site = (data.get("site") or "").strip()
    try:
        page = int(data.get("page") or 1)
    except (TypeError, ValueError):
        page = 1
    if query and len(query) > 240:
        return jsonify({"ok": False, "error": "Busca grande demais."}), 400
    from quality import blocked, run_search
    if url:
        try:
            url = _clean_url(url)
        except ValueError as e:
            return jsonify({"ok": False, "error": str(e)}), 400
        if blocked(url):
            return jsonify({"ok": False, "error": "Esse site não é permitido (vazamento ou pirataria)."}), 400
    try:
        result = run_search(query, url=url, page=page, data=data, site=site)
    except Exception as e:  # noqa: BLE001
        return jsonify({"ok": False, "error": f"Erro na busca: {e}"}), 500
    if not result.get("ok"):
        return jsonify(result), 422
    return jsonify(result)




if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    app.run(host="0.0.0.0", port=port, debug=False)
