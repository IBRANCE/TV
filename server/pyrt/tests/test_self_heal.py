# -*- coding: utf-8 -*-
"""pyrt 运行期自愈的最小回归：监听失效后必须自己重绑，忙的时候必须不动。

为什么要这个测试（2026-11-30）：iOS 切后台会挂起进程，回前台后监听 socket
可能已被系统收走。pyrt 的自愈是「自己探自己 → 关掉旧监听 → 外层重建」，
两条路径任何一条断了，用户看到的就是「后台回来 .py 源全报 jsRuntime 错」。

三个断言对应三条必须成立的规则：
  1. 探活连续 down → 重建；
  2. fd 被系统收走 → serve_forever 退出 → 重建；
  3. 连得上但没响应（忙）→ **绝不动**（重绑会掐掉在途请求）。

单测不依赖任何第三方库（pyrt 的 requests/bs4 都是可选的）。

跑法：
    python -m unittest discover -s server/pyrt/tests -v
"""
import os
import socket
import sys
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


PORT = _free_port()

# ★ 环境变量必须在 import pyrt 之前设好：_HEAL_ENABLED / 端口都是模块级初值。
os.environ.update({
    "PYRT_SELF_HEAL": "1",
    "PYRT_HEAL_INTERVAL": "0.3",   # 代码里有 1.0s 下限，实际每轮 1s
    "PYRT_HEAL_FAILS": "2",
    "PYRT_PORT": str(PORT),
    "PYRT_BIND": "127.0.0.1",
    "PYRT_SCRIPTS": os.path.join(HERE, "_scripts"),
})

import pyrt  # noqa: E402


def _wait(pred, timeout, what):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if pred():
            return
        time.sleep(0.1)
    raise AssertionError("timeout waiting for %s" % what)


class SelfHealTest(unittest.TestCase):
    """整个类共用一条 _serve_with_supervisor 线程。

    这条循环按设计是**永不退出**的（进程活着就一直保活），所以每个用例自己
    起一条会撞端口；共用一条、只观察 created 的增长即可。
    """

    @classmethod
    def setUpClass(cls):
        cls.created = []
        cls.orig_server = pyrt.ThreadingHTTPServer
        # ★ staticmethod 包一层：裸函数挂到类属性上会被当成描述符，
        #   通过 self.orig_probe 取到的是**绑定方法**（多一个 self 参数），
        #   再赋回 pyrt._probe_once 就会变成「4 个参数」的怪东西。
        cls.orig_probe = staticmethod(pyrt._probe_once)

        def factory(addr, handler):
            srv = cls.orig_server(addr, handler)
            cls.created.append(srv)
            return srv

        pyrt.ThreadingHTTPServer = factory
        cls.thread = threading.Thread(target=pyrt._serve_with_supervisor, daemon=True)
        cls.thread.start()
        _wait(lambda: pyrt._probe_bound("127.0.0.1", PORT, timeout=1.0) == 1, 6.0,
              "first bind")

    @classmethod
    def tearDownClass(cls):
        pyrt._probe_once = cls.orig_probe
        pyrt.ThreadingHTTPServer = cls.orig_server
        if cls.created:
            pyrt._force_stop(cls.created[-1])

    def tearDown(self):
        pyrt._probe_once = self.orig_probe
        _wait(lambda: pyrt._probe_bound("127.0.0.1", PORT, timeout=1.0) == 1, 8.0,
              "service up between tests")

    def test_busy_does_not_rebind(self):
        """连得上但没响应 = 忙，重绑会掐掉在途请求，必须不动。"""
        before = len(self.created)
        pyrt._probe_once = lambda *a, **k: 0
        time.sleep(3.0)   # 每轮 1s，跑够 3 轮仍然"忙"
        self.assertEqual(len(self.created), before, "busy 时不应重建监听")

    def test_probe_down_triggers_rebind(self):
        """探活连续 down（监听"在接受但死了"的典型形态）→ 必须重建。"""
        before = len(self.created)
        pyrt._probe_once = lambda *a, **k: -1
        _wait(lambda: len(self.created) > before, 8.0, "rebind after probe down")
        pyrt._probe_once = self.orig_probe
        _wait(lambda: pyrt._probe_bound("127.0.0.1", PORT, timeout=1.0) == 1, 6.0,
              "service up after rebind")

    def test_listener_socket_lost_triggers_rebind(self):
        """fd 被系统收走（直接关掉监听 socket）→ serve_forever 退出 → 重建。"""
        before = len(self.created)
        self.created[-1].server_close()
        _wait(lambda: len(self.created) > before, 8.0, "rebind after fd loss")
        _wait(lambda: pyrt._probe_bound("127.0.0.1", PORT, timeout=1.0) == 1, 6.0,
              "service up after fd loss")


if __name__ == "__main__":
    unittest.main(verbosity=2)
