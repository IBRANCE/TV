# -*- coding: utf-8 -*-
"""base.spider 桩：welfare-js 里的 Spider 都继承它。

真实客户端由 vbox 壳提供；这里补齐脚本实际会调用到的方法：
  - getProxyUrl / localProxy / getCache / setCache / delCache
  - fetch / post / get（实测 baopianku、juhe 等大量使用，返回 requests.Response）
  - session / headers（脚本直接读写这两个属性）
"""

import requests

DEFAULT_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
              "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")


class Spider(object):
    def __init__(self, *args, **kwargs):
        self.session = requests.Session()
        self.headers = {"User-Agent": DEFAULT_UA}

    # 不少脚本的 Spider 定义了 __init__ 却没调 super()，直接 self.session 会 AttributeError
    # （实测 91dashen）。用惰性属性兜住，两种写法都能跑。
    @property
    def session(self):
        s = self.__dict__.get("_session")
        if s is None:
            s = requests.Session()
            self.__dict__["_session"] = s
        return s

    @session.setter
    def session(self, value):
        self.__dict__["_session"] = value

    @property
    def headers(self):
        # 不能叫 _headers：基类还有 _headers() 方法，脚本若写 self.headers = {...}
        # 会在实例上把它覆盖成 dict，下一次 self._headers(...) 就报
        # "dict object is not callable"（实测 pandalive/oumei 一类被连坐）。
        h = self.__dict__.get("_base_headers")
        if h is None:
            h = {"User-Agent": DEFAULT_UA}
            self.__dict__["_base_headers"] = h
        return h

    @headers.setter
    def headers(self, value):
        self.__dict__["_base_headers"] = value

    # 脚本普遍写 super().init(extend)；基类没有这个方法时 init 直接 AttributeError，
    # 后续依赖 init 结果的属性（api_cache 等）全部缺失。
    def init(self, extend=""):
        return None

    # 部分脚本（实测 tuite）在 __init__ 里直接 `if not self.host` 就下判断，
    # 但基类从来没有 host；用惰性属性兜底，脚本自己的探测逻辑会把它填上。
    @property
    def host(self):
        return self.__dict__.get("_host", "")

    @host.setter
    def host(self, value):
        self.__dict__["_host"] = value

    # ---------- 客户端能力 ----------
    def getProxyUrl(self, *args, **kwargs):
        # 图片代理前缀。返回空串 = 图片走原始 URL。
        return ""

    def localProxy(self, param):
        return None

    def getCache(self, key):
        return None

    def setCache(self, key, value, expires=0):
        return True

    def delCache(self, key):
        return True

    def isVideoFormat(self, url):
        return False

    def manualVideoCheck(self):
        return False

    def getName(self):
        return self.__class__.__name__

    def destroy(self):
        pass

    # ---------- HTTP 快捷方法 ----------
    def _headers(self, headers):
        h = self._base_header_dict()
        if headers:
            h.update(headers)
        return h

    def _base_header_dict(self):
        # headers 可能是 dict（普通源）也可能是 UA 列表（wangluo_zhibo/zhibo_pingtai
        # 一类多 UA 源）——dict(列表) 直接 ValueError，取首个 dict 元素兜底。
        base = getattr(self, "headers", None)
        if isinstance(base, dict):
            return dict(base)
        if isinstance(base, (list, tuple)):
            for item in base:
                if isinstance(item, dict):
                    return dict(item)
        return {"User-Agent": DEFAULT_UA}

    def fetch(self, url=None, headers=None, timeout=15, verify=False, **kwargs):
        # 不能调 self._headers(headers)：不少源脚本会重定义 _headers()（签名不同），
        # 一旦被基类 fetch 调到就是 TypeError 连坐。这里直接内联合并逻辑。
        h = self._base_header_dict()
        if headers:
            h.update(headers)
        return self.session.get(url, headers=h,
                                timeout=timeout, verify=verify, **kwargs)

    def get(self, url=None, headers=None, timeout=15, verify=False, **kwargs):
        return self.fetch(url, headers=headers, timeout=timeout, verify=verify, **kwargs)

    def post(self, url=None, data=None, json=None, headers=None, timeout=15,
             verify=False, **kwargs):
        h = dict(getattr(self, "headers", None) or {"User-Agent": DEFAULT_UA})
        if headers:
            h.update(headers)
        return self.session.post(url, data=data, json=json, headers=h,
                                 timeout=timeout, verify=verify, **kwargs)

    def put(self, url=None, data=None, headers=None, timeout=15, verify=False, **kwargs):
        return self.session.put(url, data=data, headers=self._headers(headers),
                                timeout=timeout, verify=verify, **kwargs)
