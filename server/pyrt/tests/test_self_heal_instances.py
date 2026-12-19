# -*- coding: utf-8 -*-
"""pyrt 实例缓存自愈的回归：整站空 → 丢实例重建 → 以重试结果为准。

为什么要有这个测试（2026-12-17 实测 mimei_py）：实例按 (api, ext) 永久缓存，
脚本 init 又把探到的站点域名钉在实例上；站点换域名后旧实例整站回空，活着的源
被掩盖成空源，只有 POST /_put/ 清空缓存才恢复。这里钉住自愈的边界：

  1. home / category / search 整站空 → 重建一次，返回新实例的数据；
  2. 重建后仍空 → 照空返回，每次请求最多重建一次（不做死循环）；
  3. detail / play 不参与（空结果另有成因，重建只会白付一次 init）；
  4. list 非空、只有 class 空 → 不算整站空，不重建。

★ 文件名必须排在 test_self_heal.py 之后（按 ASCII 排序 . < _）：那个用例在
  import pyrt 之前设环境变量（自愈开关/端口）来定模块常量。若本文件先 import，
  它的端口会退回默认 19331，撞上正在跑的真实 pyrt。

跑法：
    python -m unittest discover -s server/pyrt/tests -v
"""
import json
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

import pyrt  # noqa: E402


# 假源：init 计数落盘（重建会重新 exec 本文件，模块级变量活不过去）。
# heal_after 之前的实例「探不到域名」→ 整站空；之后才拿到数据。
_FAKE_SPIDER = '''# -*- coding: utf-8 -*-
import json
import os

STATE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "%(state)s")


def _state():
    with open(STATE) as f:
        return json.load(f)


def _bump():
    st = _state()
    st["inits"] += 1
    with open(STATE, "w") as f:
        json.dump(st, f)
    return st["inits"]


class Spider:
    def __init__(self):
        self.ready = False

    def init(self, ext):
        st = _state()
        self.ready = _bump() > st.get("heal_after", 1)

    def homeContent(self, filter):
        if _state().get("shape") == "half":
            # 只有 list、没有 class：不是「整站空」
            return {"class": [], "list": [{"vod_id": "9", "vod_name": "half"}]}
        if not self.ready:
            return {"class": [], "list": []}
        return {"class": [{"type_id": "guochan", "type_name": "国产"}],
                "list": [{"vod_id": "1", "vod_name": "a"}]}

    def categoryContent(self, tid, pg, filter, extend):
        if not self.ready:
            return {"list": []}
        return {"page": 1, "list": [{"vod_id": "2", "vod_name": "b"}]}

    def searchContent(self, key, quick, pg):
        if not self.ready:
            return {"list": []}
        return {"list": [{"vod_id": "3", "vod_name": "c"}]}

    def detailContent(self, ids):
        # 空 detail 属正常形态（缺集），不该触发重建
        return {"list": []}

    def playerContent(self, flag, id, vipFlags):
        return {}
'''


class InstanceHealTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="pyrt-heal-")
        self.orig_py_dir = pyrt.PY_DIR
        self.orig_instances = dict(pyrt._instances)
        with pyrt._lock:
            pyrt._instances.clear()
        pyrt.PY_DIR = self.tmp

    def tearDown(self):
        pyrt.PY_DIR = self.orig_py_dir
        with pyrt._lock:
            pyrt._instances.clear()
            pyrt._instances.update(self.orig_instances)
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _make_site(self, name, heal_after=1, shape="full"):
        """落一个假源 + 它的计数文件，返回 (可传给 call_action 的 api, 计数文件)。"""
        state = "state_%s.json" % name
        with open(os.path.join(self.tmp, state), "w") as f:
            json.dump({"inits": 0, "heal_after": heal_after, "shape": shape}, f)
        with open(os.path.join(self.tmp, name + ".py"), "w", encoding="utf-8") as f:
            f.write(_FAKE_SPIDER % {"state": state})
        return name + ".py", os.path.join(self.tmp, state)

    def _inits(self, state):
        with open(state) as f:
            return json.load(f)["inits"]

    def test_home_empty_rebuilds_and_uses_retry_result(self):
        api, state = self._make_site("home")
        out = pyrt.call_action(api, "", "home", {})
        self.assertEqual([x["vod_id"] for x in out["list"]], ["1"],
                         "应返回重建后实例的数据，而不是首个实例的空")
        self.assertEqual(self._inits(state), 2, "整站空 → 重建一次")
        # 已经拿到数据：再请求不能继续重建
        pyrt.call_action(api, "", "home", {})
        self.assertEqual(self._inits(state), 2)

    def test_category_empty_rebuilds(self):
        api, state = self._make_site("cat")
        out = pyrt.call_action(api, "", "category", {"tid": "guochan"})
        self.assertEqual([x["vod_id"] for x in out["list"]], ["2"])
        self.assertEqual(self._inits(state), 2)

    def test_search_empty_rebuilds(self):
        api, state = self._make_site("srch")
        out = pyrt.call_action(api, "", "search", {"wd": "a"})
        self.assertEqual([x["vod_id"] for x in out["list"]], ["3"])
        self.assertEqual(self._inits(state), 2)

    def test_detail_and_play_do_not_rebuild(self):
        for action, payload in (("detail", {"ids": ["1"]}), ("play", {"flag": "", "id": "1"})):
            api, state = self._make_site("noheal_" + action)
            pyrt.call_action(api, "", action, payload)
            self.assertEqual(self._inits(state), 1, action + " 不该触发重建")

    def test_empty_after_rebuild_returns_empty_once_per_request(self):
        api, state = self._make_site("hopeless", heal_after=99)
        out = pyrt.call_action(api, "", "home", {})
        self.assertEqual(out.get("list"), [], "重建后仍空 → 照空返回，不当报错")
        self.assertEqual(self._inits(state), 2, "每次请求最多重建一次")
        # 第二次请求：复用上轮重建出的实例 → 再重建一次，共 3 次 init（仍是每请求一次）
        pyrt.call_action(api, "", "home", {})
        self.assertEqual(self._inits(state), 3, "下一次请求也只重建一次，不是无限循环")

    def test_non_empty_does_not_rebuild(self):
        api, state = self._make_site("healthy", heal_after=0)
        out = pyrt.call_action(api, "", "home", {})
        self.assertTrue(out["list"])
        self.assertEqual(self._inits(state), 1)

    def test_class_empty_but_list_filled_is_not_site_empty(self):
        api, state = self._make_site("half", shape="half")
        out = pyrt.call_action(api, "", "home", {})
        self.assertEqual(out["class"], [])
        self.assertEqual(self._inits(state), 1, "list 非空不算整站空，不该重建")


if __name__ == "__main__":
    unittest.main(verbosity=2)
