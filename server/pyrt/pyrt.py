# -*- coding: utf-8 -*-
"""Python 源侧车：与 drpy 运行时同协议，给 tv 后端当 jsRuntime 用。

  POST /{site}/{action}
    X-DRPY-Api  脚本地址（URL 编码）：.js -> 转发给 drpy；.py -> 本地执行
    X-DRPY-Ext  站点 ext（URL 编码）

为什么做成"路由器"而不是新加一个 policy 键：
  后端只认 policy.json 的 jsRuntime 一个地址；把 .js 转发给 drpy(19330)、
  .py 自己执行，就不必改 Java 侧分派（改动面最小）。
"""

import gzip
import importlib.util
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import traceback
import urllib.parse
import urllib.request
import warnings

# ---------------------------------------------------------------------------
# iOS 端内 CPython（Python-Apple-support）默认不配置 C stdio：sys.stdout /
# sys.stderr 可能是 None。后果不是"日志少了"——第一次 print() 就抛
# AttributeError，pyrt 起来即退出，而 PyErr_Print 也写不出任何东西
# （真机实测 2026-11-26：py.log 里只有 "[tv-py] pyrt exited with error"，
# 没有 traceback）。这里显式接到 TV_PY_LOG；其它端该变量为空且流本来可用，
# 行为不变。
# ---------------------------------------------------------------------------
_TV_PY_LOG = os.environ.get("TV_PY_LOG", "")
if sys.stdout is None or sys.stderr is None:
    try:
        _fallback_stream = open(_TV_PY_LOG or os.devnull, "a", buffering=1,
                                 encoding="utf-8", errors="replace")
    except Exception:
        _fallback_stream = None
    if sys.stdout is None:
        sys.stdout = _fallback_stream
    if sys.stderr is None:
        sys.stderr = _fallback_stream if _fallback_stream is not None else sys.stdout

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer  # noqa: E402

"""
vbox 客户端本身给 requests 打了「代理 + verify=False」补丁（上游逆向文档原文），
这批站点大量用过期/自签证书（实测 91porna 直接 SSLError）。侧车保持同样行为，
否则明明客户端能用的源在我们这里全是证书错。
"""
warnings.filterwarnings("ignore")
try:
    import requests as _requests

    _orig_request = _requests.Session.request

    def _insecure_request(self, method, url, **kwargs):
        kwargs.setdefault("verify", False)
        return _orig_request(self, method, url, **kwargs)

    _requests.Session.request = _insecure_request
except Exception:
    pass

PORT = int(os.environ.get("PYRT_PORT", "19331"))
"""
监听地址。桌面/插件跑回环（默认），跨机部署时必须是 0.0.0.0 —— 否则对端
（apiserver → http://<对方地址>:19331）连不上，表现是"运行时健康但源全超时"。
与 drpy 的 DRPY_BIND 同一个坑，同一个解法。
"""
BIND = os.environ.get("PYRT_BIND", "127.0.0.1")
DRPY_UPSTREAM = os.environ.get("PYRT_DRPY", "").rstrip("/")
"""
`.js` 转发目标。启动时会主动解析（见 `_resolve_drpy`），不依赖写死的端口。

★ 为什么要探测（2026-11-27）：drpy 的端口是**协商**出来的（9330 被占会顺延到
  9331…，PC/fpk 的插件管理器就是这么做的），而以前这里写死 9330 —— drpy 一
  顺延，pyrt 转发 `.js` 就 Connection refused，表现是「.js 源全部 drpy forward
  失败」而 `.py` 正常。现在按候选端口探一遍 `/health`，转发失败时再探一次。
"""
_DRPY_CANDIDATE_PORTS = (9330, 9331, 9332, 9333, 9334)
_drpy_ok = False
_drpy_at = 0.0

HERE = os.path.dirname(os.path.abspath(__file__))


def _read_plugin_meta():
    """读插件目录里的 manifest.json，供 /health 自报版本/兼容标识/能力位。

    清单是构建时复制进插件目录的版本真源；源码目录直接跑时没有这个文件，
    用兜底值保证健康检查仍可用（旧壳只看 ok/js，多出的字段会被忽略）。
    """
    fallback = {"version": "0.0.0", "compatId": "tv.pyrt.v1", "capabilities": ["py"]}
    try:
        with open(os.path.join(HERE, "manifest.json"), "r", encoding="utf-8") as f:
            mf = json.load(f)
        caps = mf.get("capabilities")
        return {
            "version": str(mf.get("version") or fallback["version"]),
            "compatId": str(mf.get("compatId") or mf.get("compat_id")
                            or fallback["compatId"]),
            "capabilities": [str(x) for x in caps if isinstance(x, str)]
                            if isinstance(caps, list) else fallback["capabilities"],
        }
    except Exception:
        return fallback


_PLUGIN_META = _read_plugin_meta()

"""
脚本根目录。默认 `<pyrt.py 所在目录>/scripts`；插件/独立部署把数据卷挂进来即可。

为什么单独给环境变量：源脚本是**私有内容**（不入公开库），加载器本身要入库。
脚本与加载器的生命周期不同（数据目录如 `/data/py-scripts` vs 插件安装目录）——
改源不用重装插件，升级插件也不会冲掉用户导入的源。
"""
SCRIPTS_DIR = os.environ.get("PYRT_SCRIPTS") or os.path.join(HERE, "scripts")
PY_DIR = os.path.join(SCRIPTS_DIR, "py")
BASE_DIR = SCRIPTS_DIR

"""远程脚本落盘后的复用时长（秒）。

源包规范要求站点 api 是**绝对 URL**（脚本由源服务托管，壳子只管加载），
所以 pyrt 必须能自己把脚本取下来。取下来的副本复用一天：源站换了实现
隔天能跟上，又不至于每次搜索都拉一遍。
"""
_REMOTE_TTL = 86400

_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
       "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")

sys.path.insert(0, BASE_DIR)
sys.path.insert(0, PY_DIR)
"""
插件包自带的 scripts 目录永远在 sys.path 上。

为什么必须加这一条：外部脚本目录由 `PYRT_SCRIPTS` 指过来时，
`sys.path` 只有那个数据目录。而 `base/spider.py` 是**随插件包发布**的
（在 `<插件目录>/scripts/base`），数据目录里通常没有 —— 指过来之后
`from base.spider import Spider` 就 ImportError，所有 .py 源全挂，
但 /health 仍然 ok（它是纯静态响应），非常难查。
数据目录里有同名 base 时仍优先用数据目录的（insert 在更前面）。
"""
_DEFAULT_SCRIPTS = os.path.join(HERE, "scripts")
if _DEFAULT_SCRIPTS not in sys.path:
    # append 而不是 insert(0)：数据目录里的 base 优先，插件自带只作兜底
    sys.path.append(_DEFAULT_SCRIPTS)
# 插件包自带依赖（pip --target vendor），不要求用户先装到系统 Python。
# 目录不存在时静默跳过：开发机上用系统 site-packages 更方便。
_VENDOR = os.path.join(HERE, "vendor")
if os.path.isdir(_VENDOR):
    sys.path.insert(0, _VENDOR)

_lock = threading.Lock()
_instances = {}
_seq = 0


def log(*a):
    # stdout 不可用时不要因为日志把服务本身带走（端内 CPython 的流是 None 的历史坑）
    try:
        print("[pyrt]", *a, flush=True)
    except Exception:
        pass


def _ascii_url(u):
    """非 ASCII 路径/查询转百分号编码。

    urllib 只接受 ASCII，中文文件名（`py/枝枝影视.py`）直接
    UnicodeEncodeError → 整站恒不可用。已有的 %XX 必须保留，否则二次编码。
    """
    p = urllib.parse.urlsplit(u)
    return urllib.parse.urlunsplit((
        p.scheme,
        p.netloc,
        urllib.parse.quote(p.path, safe="/%"),
        urllib.parse.quote(p.query, safe="=&%"),
        p.fragment,
    ))


def _gunzip_in_place(path):
    """是 gzip 就原地解压。

    有的源站直接吐 gzip 字节却不带 Content-Encoding（实测 2026-12-20
    pan.szfx.top），urllib 不会解 → 落盘的 .py 含 \\x00，import 报
    SyntaxError。按魔数解，不看响应头。
    """
    with open(path, "rb") as f:
        if f.read(2) != b"\x1f\x8b":
            return
        f.seek(0)
        data = gzip.decompress(f.read())
    with open(path, "wb") as w:
        w.write(data)


def _fetch_remote(api):
    """把 http(s) 上的源脚本按需落盘到 PY_DIR，返回本地路径。

    为什么要有这个：源包规范写死了"站点 api 必须是绝对 http(s) URL"
    （脚本由源服务托管，不归壳子维护），而 pyrt 只能 import 本地文件。
    没有这一步，PC / fpk / TV 上的 .py 源一律 `FileNotFoundError`。

    落在 PY_DIR 而不是独立缓存目录：这样三端的脚本目录天然一致，都由
    PYRT_SCRIPTS 决定，不需要各端导入流程各写一份"把 py 落盘"的逻辑。

    目录以只读方式挂载（`:ro`）写不进去时
    退到临时目录 —— 本次进程内照样能跑，只是不跨重启缓存。
    """
    name = os.path.basename(urllib.parse.urlparse(api).path) or "spider.py"
    if not name.endswith(".py"):
        name += ".py"

    def download(dst_dir, tag):
        os.makedirs(dst_dir, exist_ok=True)
        dst = os.path.join(dst_dir, name)
        tmp = dst + ".part"
        req = urllib.request.Request(_ascii_url(api), headers={"User-Agent": _UA})
        with urllib.request.urlopen(req, timeout=45) as r, open(tmp, "wb") as f:
            shutil.copyfileobj(r, f)
        _gunzip_in_place(tmp)
        os.replace(tmp, dst)
        log("fetched" + tag, name, "<-", api[:90])
        return dst

    local = os.path.join(PY_DIR, name)
    try:
        if os.path.exists(local) and (time.time() - os.path.getmtime(local)) < _REMOTE_TTL:
            return local
    except OSError:
        pass
    # 先探可写性再下载，不能靠 `except OSError` 兜底判断只读：
    # urllib.error.URLError 是 OSError 的子类，网络不通会被误判成"目录只读"，
    # 日志把排查方向指错（实测踩到：明明只是脚本进程连不上宿主）。
    if _can_write(PY_DIR):
        return download(PY_DIR, "")
    log("cache dir not writable, falling back to temp:", PY_DIR)
    return download(tempfile.mkdtemp(prefix="pyrt-remote-"), "(temp)")


def _can_write(d):
    """目录能不能写（真正建个文件试，别靠 stat 猜）。"""
    try:
        os.makedirs(d, exist_ok=True)
        probe = os.path.join(d, ".write-probe")
        with open(probe, "wb"):
            pass
        os.remove(probe)
        return True
    except OSError:
        return False


def _resolve_api(api):
    """把 X-DRPY-Api 解析成本地脚本绝对路径（http(s) 上的按需落盘）。

    三种坏 api 都要给明确错误：`spec_from_file_location` 对空串（拼成目录）和
    未知扩展名都返回 None，随后 `module_from_spec(None)` 抛
    `AttributeError: 'NoneType' object has no attribute 'loader'` —— 这个报错
    完全不指向真正原因（漏发请求头），实测排查了两轮才定位。
    """
    if not api:
        raise ValueError("missing X-DRPY-Api header（只有路径段不够，pyrt 靠这个头找脚本）")
    if api.startswith(("http://", "https://")):
        # 源包规范下的正常形态：脚本由源服务托管，本地只留副本
        api = _fetch_remote(api)
    elif not os.path.isabs(api):
        api = os.path.join(PY_DIR, api)
    if os.path.isdir(api):
        raise IsADirectoryError("api 是目录而不是脚本: " + api)
    if not os.path.exists(api):
        raise FileNotFoundError("py script not found: " + api)
    return api


def _cache_key(api_path, ext):
    """实例缓存键：脚本绝对路径 + ext。两处拼法必须一致，所以只留这一个入口。"""
    return api_path + "|" + (ext or "")


def _drop_instance(api, ext):
    """丢掉 (api, ext) 的缓存实例，下次 load_spider 重新 import + init。

    整站空自愈用（见 call_action）：脚本没有「重新探域名」的入口，init 探到的
    域名钉在实例属性上，只能换新实例。
    """
    try:
        key = _cache_key(_resolve_api(api), ext)
    except Exception as e:
        log("drop instance failed", type(e).__name__, str(e)[:120])
        return
    with _lock:
        _instances.pop(key, None)


def load_spider(api, ext):
    """按 (脚本路径, ext) 缓存实例；ext 变了要重新 init。"""
    api = _resolve_api(api)
    key = _cache_key(api, ext)
    with _lock:
        if key in _instances:
            return _instances[key]
    global _seq
    _seq += 1
    name = "_pyrt_%d_%s" % (_seq, os.path.splitext(os.path.basename(api))[0])
    spec = importlib.util.spec_from_file_location(name, api)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    cls = getattr(mod, "Spider", None)
    if cls is None:
        raise RuntimeError("no Spider class in " + api)
    # 注入代理基址：必须在实例化之前挂到类上。有的脚本在 __init__ 就拼
    # proxy_base（如 hjsq 的封面/图帖）；先实例再挂实例属性已经晚了，
    # 结果是 vod_pic/play 只剩 "&url=..."，图和播放全是死链。
    try:
        _pkey = getattr(cls, "PLATFORM_KEY", "") or os.path.splitext(os.path.basename(api))[0]
        _pbase = "http://127.0.0.1:%d/proxy?do=py&key=%s" % (PORT, _pkey)
        cls.getProxyUrl = lambda *a, **k: _pbase
    except Exception:
        pass
    sp = cls()
    init = getattr(sp, "init", None)
    if callable(init):
        try:
            init(ext or "")
        except Exception as e:
            log("init warn", os.path.basename(api), type(e).__name__, str(e)[:120])
    with _lock:
        _instances[key] = sp
    log("loaded", os.path.basename(api))
    return sp


def _params(fn):
    """取位置参数列表 [(name, default)]（排除 self），拿不到就返回 None。"""
    try:
        import inspect
        return [(p.name, p.default) for p in inspect.signature(fn).parameters.values()
                if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD) and p.name != "self"]
    except Exception:
        return None


def _call_named(fn, values):
    """按函数签名的参数名逐个填值；未知参数用默认值/空串。

    这批脚本签名不统一（实测 searchContent 有 (key)/(key,quick)/(key,quick,pg) 三种，
    pg 的默认值还有 int 1 和 str "1" 两种）。按名字填比按位置猜稳。
    """
    import inspect
    params = _params(fn)
    if params is None:
        return fn(*values.get("_fallback", []))
    args = []
    for name, default in params:
        if name in values:
            v = values[name]
            if name in ("pg", "page") and isinstance(default, int) and not isinstance(default, bool):
                try:
                    v = int(v)
                except Exception:
                    pass
            args.append(v)
        elif default is inspect._empty:
            args.append("")
        else:
            break
    return fn(*args)


def dispatch(sp, action, body):
    b = body or {}
    if action == "home":
        fn = getattr(sp, "homeContent", None)
        if not callable(fn):
            return {}
        return fn(False)
    if action == "category":
        fn = getattr(sp, "categoryContent", None)
        if not callable(fn):
            return {}
        return _call_named(fn, {
            "tid": str(b.get("tid") or b.get("id") or ""),
            "id": str(b.get("tid") or b.get("id") or ""),
            # 部分源签名是 cid（实测 xiongmao/baopianku），不补别名会永远落到默认值
            "cid": str(b.get("tid") or b.get("id") or ""),
            "pg": str(b.get("pg") or b.get("page") or "1"),
            "page": str(b.get("pg") or b.get("page") or "1"),
            "filter": bool(b.get("filter")),
            "extend": b.get("extend") or {},
            # 也有源把第四参写成 ext/exts（CatVod 老约定）
            "ext": b.get("extend") or {},
            "exts": b.get("extend") or {},
        })
    if action == "search":
        fn = getattr(sp, "searchContent", None)
        if not callable(fn):
            return {}
        key = str(b.get("wd") or b.get("key") or "")
        return _call_named(fn, {
            "key": key, "wd": key, "searchkey": key,
            "quick": b.get("quick") is True,
            "pg": str(b.get("pg") or "1"),
            "page": str(b.get("pg") or "1"),
            "_fallback": [key],
        })
    if action == "detail":
        fn = getattr(sp, "detailContent", None)
        if not callable(fn):
            return {}
        ids = b.get("ids")
        if not isinstance(ids, list):
            ids = [b.get("id") if b.get("id") is not None else ids]
        ids = [str(x) for x in ids]
        return _call_named(fn, {"ids": ids, "id": ids, "array": ids,
                                "_fallback": [ids]})
    if action == "play":
        fn = getattr(sp, "playerContent", None)
        if not callable(fn):
            return {}
        flag, vid = str(b.get("flag") or ""), str(b.get("id") or "")
        return _call_named(fn, {
            "flag": flag, "id": vid, "url": vid, "vodId": vid, "pid": vid, "ids": vid,
            "vipFlags": b.get("vipFlags") or [],
            "_fallback": [flag, vid],
        })
    if action == "proxy":
        fn = getattr(sp, "localProxy", None)
        if not callable(fn):
            return {}
        return fn(b)
    raise ValueError("unknown action: " + action)


_EMPTY_HEAL_FNS = {"home": "homeContent", "category": "categoryContent",
                   "search": "searchContent"}


def _site_empty(out):
    """响应是不是「整站空」：class 与 list 双双为空。

    只认两者同时为空：class 非空说明脚本自己探到了分类（有的源分类写死，数据
    全靠 category），list 非空说明有内容。任一非空都可能只是「这个 tab / 关键词
    真没内容」，重建实例只会白付一次 init（有的源 init 要发三四次网络探测）。
    """
    if not isinstance(out, dict):
        return False
    return not out.get("class") and not out.get("list")


def call_action(api, ext, action, payload):
    """取实例执行 action；整站空时丢实例重建、重试一次，以重试结果为准。

    为什么需要（2026-12-17 实测 mimei_py）：实例按 (api, ext) 永久缓存，脚本
    init 又会探活并记住站点域名，站点换域名后旧实例整站回空，把活着的源掩盖成
    「空源」，只有 POST /_put/ 清空 _instances 才恢复。整站空是这套缓存唯一可
    观测的症状，所以自愈点放在这里。

    play/detail 不参与：那两类的空结果另有成因（缺集、parse 形态），重建只会多
    付一次 init。重试结果不再判空「再重建」——否则空源每次请求都重建，等于把
    自愈变成对站点的连击。
    """
    sp = load_spider(api, ext)
    out = dispatch(sp, action, payload)
    if action not in _EMPTY_HEAL_FNS:
        return out
    if not callable(getattr(sp, _EMPTY_HEAL_FNS[action], None)):
        return out
    if not _site_empty(out):
        return out
    try:
        _drop_instance(api, ext)
        sp = load_spider(api, ext)
        healed = dispatch(sp, action, payload)
    except Exception as e:
        # 重建失败保留原空结果：空列表本身是合法响应，不该因为自愈变成报错
        log("empty result -> rebuild failed", action, type(e).__name__, str(e)[:120])
        return out
    log("empty result -> instance rebuilt", action, os.path.basename(str(api))[:80])
    return healed


def _is_js_api(api):
    """判"这个 api 该转给 drpy 还是本地 Python 执行"。

    三个都要认（配置里都真实出现过）：
    - `.../drpy2.min.js`（标准）
    - `.../a.js?v=3`（带版本参数；只判 endswith 会漏，这类源会被当 py 路径去 import）
    - `js:<内联源码>`（drpy 的调试语法，实测用来验证链路）
    """
    if not api:
        return False
    a = api.lower()
    if a.startswith("js:"):
        return True
    path = a.split("?")[0].split("#")[0]
    return path.endswith(".js") or path.endswith(".mjs")


def _drpy_alive(base):
    """这个地址是不是一个活着的 JS 运行时（drpy 或 TV 的内置 QuickJS）？

    两种 /health 形状都要认：
      drpy      → {"ok":true,"service":"tv-drpy","py":false,"js":true,...}
      QuickJS   → {"ok":true,"service":"quickjs","py":false,"caps":{"js":true,...}}
    只判 `"js":true` 字样即可覆盖两者；不能判 `py`（QuickJS 也是 py:false）。
    """
    if not base:
        return False
    try:
        with urllib.request.urlopen(base.rstrip("/") + "/health", timeout=1.5) as r:
            if r.status != 200:
                return False
            body = r.read(1024).decode("utf-8", "replace")
            # 别把自己当上游（误配 PYRT_DRPY 指向 pyrt 自己时会无限自转发）
            if '"service":"pyrt"' in body.replace(" ", ""):
                return False
            return '"js":true' in body.replace(" ", "") or "drpy" in body.lower()
    except Exception:
        return False


def _resolve_drpy(force=False):
    """确定 `.js` 转发目标：已配置地址优先，其次按候选端口探测。

    ★ 只在启动与「转发失败」时调用，**不要放进 /health** —— 宿主探活用 800ms
      超时，探测多端口会把健康检查拖成假死（2026-11-27 实测过同类问题）。
    """
    global DRPY_UPSTREAM, _drpy_ok, _drpy_at
    now = time.time()
    # 先把候选列表与缓存状态取出来，**不要在网络探测期间持锁**。
    #
    # ★ 2026-11-27 实测（OECT，4 核 / 4GB）：旧实现把 _drpy_alive() 的网络探测
    #   放在 `with _lock` 里面，一次失败重探要串行试 5 个端口 × 1.5s = 7.5 秒，
    #   期间**所有** .py 请求都卡在 load_spider 的同一个锁上 → 宿主 8 秒超时
    #   → 整批脚本源判死、熔断打开。pyrt 是单进程，锁必须只护内存状态。
    with _lock:
        if not force and _drpy_ok and (now - _drpy_at) < 60:
            return DRPY_UPSTREAM
        cands = []
        if DRPY_UPSTREAM:
            cands.append(DRPY_UPSTREAM)
        for p in _DRPY_CANDIDATE_PORTS:
            u = "http://127.0.0.1:%d" % p
            if u not in cands:
                cands.append(u)

    found = ""
    for u in cands:
        if _drpy_alive(u):
            found = u
            break

    with _lock:
        _drpy_at = now
        if found:
            if found != DRPY_UPSTREAM:
                log("drpy upstream -> %s" % found)
            DRPY_UPSTREAM = found
            _drpy_ok = True
            return found
        _drpy_ok = False
        log("drpy upstream 不可用（试过 %s）—— .js 源会报转发失败" % ",".join(cands))
        return DRPY_UPSTREAM


def forward_drpy(handler, body):
    """把 `.js` 请求原样转给 drpy（地址失效时重探一次再试）。

    参数是 BaseHTTPRequestHandler 实例，不是 dict：
    路径用 `handler.path`，请求头在 `handler.headers` 里（一个 email.message.Message）。
    实测踩过：直接 `handler.get("X-DRPY-Api")` 会报
    `'Handler' object has no attribute 'get'` —— 转发链路整条不可用，
    而 `.py` 源照常能跑，所以很容易漏测。
    """
    for attempt in (0, 1):
        url = DRPY_UPSTREAM + handler.path
        req = urllib.request.Request(url, data=body, method="POST")
        for h in ("X-DRPY-Api", "X-DRPY-Ext", "Content-Type"):
            v = handler.headers.get(h)
            if v:
                req.add_header(h, v)
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                return r.read()
        except (urllib.error.URLError, ConnectionError, OSError):
            # 第一跳失败：drpy 可能换了端口（协商顺延/重启）→ 重探后重试一次
            if attempt == 0 and _resolve_drpy(force=True):
                continue
            raise


def parse_ext(ext):
    if not ext:
        return ""
    try:
        obj = json.loads(ext)
        if isinstance(obj, dict):
            return obj
    except Exception:
        pass
    return ext


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, data, ctype="application/json; charset=utf-8"):
        try:
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(data)
        except (ConnectionResetError, BrokenPipeError, OSError):
            # 探活只读首字节就断开（宿主自愈探针、curl -o /dev/null 都是这样），
            # 写响应时对端已关闭是正常现象。不吞掉的话 socketserver 会把整段
            # traceback 打进 py.log，真机排障时把真正的错误埋掉。
            pass

    def _serve_proxy(self):
        """图片/流代理（vbox 同形：?do=py&key=<site>&type=img|video&u=<url>&r=<referer>）。

        为什么必须有：源脚本的 getProxyUrl() 拿不到壳注入的方法时会兜底到
        127.0.0.1:18080/proxy（vbox 客户端的约定）。缺这个端点时 vod_pic 与
        播放地址全指向一个不存在的服务——表现为"能搜、封面裂、播不了"，
        而搜索接口本身完全正常，很容易漏掉。

        Range 必须透传：视频拖动、部分播放器起播都靠 206。
        """
        qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        target = (qs.get("u") or [""])[0]
        referer = (qs.get("r") or [""])[0]
        if not target:
            self._send(400, b'{"code":-1,"msg":"missing u"}')
            return
        try:
            hdrs = {
                "User-Agent": self.headers.get("User-Agent")
                or "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/87 Mobile Safari/537.36",
                "Accept": "*/*",
            }
            if referer:
                hdrs["Referer"] = referer
            rng = self.headers.get("Range")
            if rng:
                hdrs["Range"] = rng
            up = urllib.request.Request(target, headers=hdrs)
            with urllib.request.urlopen(up, timeout=45) as r:
                self.send_response(r.status)
                self.send_header("Content-Type", r.headers.get("Content-Type") or "application/octet-stream")
                for h in ("Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag"):
                    v = r.headers.get(h)
                    if v:
                        self.send_header(h, v)
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                while True:
                    chunk = r.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
        except urllib.error.HTTPError as e:
            self._send(e.code, json.dumps({"code": -1, "msg": "upstream %d" % e.code}).encode())
        except Exception as e:
            self._send(502, json.dumps({"code": -1, "msg": "proxy: %s" % e}).encode())

    def do_GET(self):
        # 图片/视频流走 GET（源站的 <img src> 与 m3u8 分片都是 GET）
        _p = urllib.parse.urlparse(self.path).path
        if _p == "/proxy":
            return self._serve_proxy()
        if self.path in ("/", "/health"):
            # caps：宿主据此判断该运行时能不能执行 .py（iOS 端内只有 drpy）
            caps = {
                "ok": True,
                "service": "pyrt",
                "version": _PLUGIN_META["version"],
                "compatId": _PLUGIN_META["compatId"],
                "capabilities": _PLUGIN_META["capabilities"],
                "py": True,
                # 用启动时解析的结果，不在这里探测（宿主探活只有 800ms）
                "js": _drpy_ok,
            }
            # ★ 必须紧凑分隔符：插件健康检查是按 contains('"ok":true') 判活的，
            #   json.dumps 默认带空格（"ok": true）会判死 → 启动 20s 超时后回滚
            #   （2026-11-26 实测：pyrt 插件装上就「启动失败」，手跑却正常）。
            self._send(200, json.dumps(caps, separators=(",", ":")).encode("utf-8"))
        else:
            self._send(404, b'{"code":-1,"msg":"not found"}')

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n) if n else b"{}"
        api = urllib.parse.unquote(self.headers.get("X-DRPY-Api") or "")
        ext = urllib.parse.unquote(self.headers.get("X-DRPY-Ext") or "")

        # .js 统一转发给 drpy，让后端只需要认一个 jsRuntime 地址
        if _is_js_api(api):
            try:
                data = forward_drpy(self, body)
                self._send(200, data)
            except Exception as e:
                self._send(200, json.dumps({"code": -1, "msg": "drpy forward: %s" % e},
                                           ensure_ascii=False).encode("utf-8"))
            return

        path = urllib.parse.urlparse(self.path).path
        # ── 脚本注入端点（跨进程/跨 uid 用）──
        # 模块跑在独立进程时，宿主的 filesDir 它读不到；独立部署同理。
        # 宿主把这些脚本 POST 过来，这里落到本进程可写的 PY_DIR。
        if path == "/proxy" or path.startswith("/proxy?"):
            return self._serve_proxy()

        if path.startswith("/_put/"):
            name = os.path.basename(urllib.parse.unquote(path[len("/_put/"):]))
            try:
                os.makedirs(PY_DIR, exist_ok=True)
                with open(os.path.join(PY_DIR, name), "wb") as f:
                    f.write(body)
                with _lock:
                    _instances.clear()
                self._send(200, json.dumps({"ok": True, "name": name}).encode())
            except Exception as e:
                self._send(200, json.dumps({"ok": False, "msg": str(e)}).encode())
            return
        if path == "/_ping":
            self._send(200, b'{"ok":true,"service":"pyrt"}')
            return

        parts = [p for p in path.split("/") if p]
        action = parts[-1] if parts else "search"
        try:
            payload = json.loads(body.decode("utf-8", "replace") or "{}")
        except Exception:
            payload = {}
        try:
            ext_key = ext if isinstance(parse_ext(ext), str) else str(ext)
            out = call_action(api, ext_key, action, payload)
            text = json.dumps(out, ensure_ascii=False, default=str)
        except Exception as e:
            tb = traceback.format_exc(limit=2)
            log("ERR", action, api, type(e).__name__, str(e)[:160])
            log(tb.replace("\n", " | ")[:400])
            msg = "%s: %s" % (type(e).__name__, e)
            # iOS 端内运行时是裁剪版（无 lxml/pyquery）；把"依赖缺失"与"源坏了"区分开
            if os.environ.get("TV_PY_TRIM"):
                if "lxml" in msg or "pyquery" in msg:
                    msg += "（iOS 端内运行时未包含 lxml/pyquery；可改用远端 pyrt）"
            text = json.dumps({"code": -1, "msg": msg},
                              ensure_ascii=False)
        self._send(200, text.encode("utf-8"))


# ---------------------------------------------------------------------------
# 运行期自愈（只有端内壳显式打开时才生效）
#
# 为什么需要：iOS 切后台会挂起进程，回前台后监听 socket 可能已被系统收走。
# 原来的 `ThreadingHTTPServer(...).serve_forever()` 只有一次绑定：
#   · fd 失效时 select 抛 OSError → serve 线程直接死，端口再也不会回来；
#   · 或 accept 的 OSError 被 socketserver 内部吞掉 → 忙等，端口"在接受
#     但永远不回包"。
# 两种都没有重建路径，表现都是「后台放一会儿回来，.py 源全报 jsRuntime 错」。
#
# 做法（与宿主 ApiServer 的看门狗同构，判据同源）：
#   1) 外层循环负责「起服务 → 挂了就关掉 → 重绑」，而不是一次绑定；
#   2) 内部 supervisor 每 3s 三态自探：up 清零、busy 绝不动、连续 2 次 down
#      才踢掉监听让外层重绑（≈6 秒恢复，与宿主 JVM 看门狗同量级）。
# 「busy 不动」是硬约束：连得上但没响应说明源脚本在忙，重绑会掐掉在途请求
# （宿主那边 2026-11-24 真机踩过同一个坑）。
#
# 默认关闭：PC 插件 / TV 上 serve() 抛错要让上层看见并重启，不能被
# 这个循环吞掉；只有 iOS 壳 setenv("PYRT_SELF_HEAL","1") 才启用。
# ---------------------------------------------------------------------------
_HEAL_ENABLED = os.environ.get("PYRT_SELF_HEAL", "") not in ("", "0", "false", "False")
_HEAL_INTERVAL = float(os.environ.get("PYRT_HEAL_INTERVAL", "3"))
_HEAL_FAILS = int(os.environ.get("PYRT_HEAL_FAILS", "2"))


def _probe_hosts(host):
    """自探目标地址：通配绑定要收回环，否则连不上自己。"""
    if host in ("", "0.0.0.0"):
        return ["127.0.0.1"]
    if host in ("::", "::0", "[::]"):
        return ["::1", "127.0.0.1"]
    return [host]


def _probe_once(host, port, timeout):
    """三态：1=有 HTTP 响应；0=连上了但没响应（忙）；-1=连不上（监听没了）。"""
    import socket
    try:
        s = socket.create_connection((host, port), timeout=1.2)
    except Exception:
        return -1
    try:
        s.settimeout(timeout)
        s.sendall(b"GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
        return 1 if s.recv(1) == b"H" else 0
    except Exception:
        # 连上了但读超时 = 忙，不是死（与 ApiServer.probeState 同判据）
        return 0
    finally:
        try:
            s.close()
        except Exception:
            pass


def _probe_bound(host, port, timeout=2.5):
    best = -1
    for h in _probe_hosts(host):
        st = _probe_once(h, port, timeout)
        if st > best:
            best = st
        if best == 1:
            break
    return best


def _force_stop(server):
    """把 serve_forever 从阻塞里踢出来。

    shutdown() 是文档给的跨线程停法，但它会等到 serve_forever 退出；某些失效
    状态下（select 不返回）只能靠关 fd 才能唤醒。两条都做，shutdown 放后台
    线程，避免它卡住 supervisor 自己。
    """
    try:
        threading.Thread(target=server.shutdown, daemon=True).start()
    except Exception:
        pass
    try:
        server.server_close()
    except Exception:
        pass


def _supervise(server, host, port, stop):
    fails = 0
    while not stop.is_set():
        stop.wait(max(1.0, _HEAL_INTERVAL))
        if stop.is_set():
            break
        st = _probe_bound(host, port)
        if st >= 0:
            if st == 0:
                log("self-heal: busy (connected, no reply); leave listener alone")
            fails = 0
            continue
        fails += 1
        log("self-heal: probe down %d/%d" % (fails, _HEAL_FAILS))
        if fails >= _HEAL_FAILS:
            log("self-heal: listener dead; forcing rebind")
            _force_stop(server)
            return


def _serve_with_supervisor():
    """外层重建循环：serve_forever 返回或抛错都重建，直到进程结束。"""
    attempt = 0
    while True:
        attempt += 1
        server = None
        stop = threading.Event()
        try:
            server = ThreadingHTTPServer((BIND, PORT), Handler)
            # 在途请求不阻塞重绑：每个请求独立线程，长脚本不会卡住 accept
            server.daemon_threads = True
            threading.Thread(target=_supervise, args=(server, BIND, PORT, stop),
                             daemon=True).start()
            server.serve_forever(poll_interval=0.5)
            log("serve_forever returned; rebinding (#%d)" % attempt)
        except KeyboardInterrupt:
            stop.set()
            raise
        except BaseException as e:
            log("serve loop error: %s: %s" % (type(e).__name__, e))
        finally:
            stop.set()
            if server is not None:
                _force_stop(server)
        # 绑定失败（端口被另一个活实例占着）时不要打爆日志
        time.sleep(1.0 if attempt < 5 else 5.0)


def serve(port=None, scripts_dir=None, drpy_upstream=None):
    """启动 HTTP 服务（阻塞）。

    <p>为什么要这个函数而不只靠 `__main__`：Chaquopy 里 `pyrt` 是被 **import** 的
    （`Python.getModule("pyrt")`），模块级常量的初值来自进程启动时的环境变量，
    而 Android 上的端口/脚本目录是 Java 侧运行时才知道的。所以这里接受参数、
    重设全局，再起服务。

    @param port          监听端口（None = 用 PYRT_PORT 初值）
    @param scripts_dir   脚本根目录（其下需有 `py/`；`base/` 可来自本 APK 的 scripts）
    @param drpy_upstream `.js` 转发目标（TV 上指向同机 QuickJS 的端口）
    """
    global PORT, DRPY_UPSTREAM, SCRIPTS_DIR, PY_DIR, BASE_DIR
    if scripts_dir:
        SCRIPTS_DIR = scripts_dir
        PY_DIR = os.path.join(scripts_dir, "py")
        BASE_DIR = scripts_dir
        # 数据目录优先；APK 自带的 scripts/base 已在模块底部 append 过，作兜底
        for p in (PY_DIR, BASE_DIR):
            if p not in sys.path:
                sys.path.insert(0, p)
        # 脚本目录变了，旧实例（按绝对路径缓存）必须丢弃
        with _lock:
            _instances.clear()
    if drpy_upstream:
        DRPY_UPSTREAM = drpy_upstream.rstrip("/")
    if port:
        PORT = int(port)
    # 起服务前先把 `.js` 上游定下来（drpy 端口可能是协商出来的）
    _resolve_drpy(force=True)
    log("serve on %s:%d, scripts=%s, drpy=%s (js=%s)"
        % (BIND, PORT, PY_DIR, DRPY_UPSTREAM, _drpy_ok))
    if _HEAL_ENABLED:
        _serve_with_supervisor()
        return
    ThreadingHTTPServer((BIND, PORT), Handler).serve_forever()


if __name__ == "__main__":
    try:
        serve()
    except KeyboardInterrupt:
        raise
    except BaseException:
        # 端内 CPython 的 stderr 可能不可用（见文件头的流兜底）；这里再直接
        # 往 TV_PY_LOG 写一份 traceback，保证真机失败时一定留得下原因。
        if _TV_PY_LOG:
            try:
                with open(_TV_PY_LOG, "a", encoding="utf-8", errors="replace") as _f:
                    _f.write("[pyrt] fatal:\n")
                    traceback.print_exc(file=_f)
                    _f.flush()
            except Exception:
                pass
        raise
