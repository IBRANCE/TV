# -*- coding: utf-8 -*-
"""中文 .py 地址的下载编码回归。

踩过（2026-12-20）：urllib 只接受 ASCII，`py/枝枝影视.py` 这类地址在
`_fetch_remote` 里直接 UnicodeEncodeError，12 个源整站恒不可用。

★ 文件名必须排在 test_self_heal*.py 之后（u > s）：那些用例靠 import pyrt
  之前设环境变量来定模块常量，先 import 会让它们撞上真实端口。
"""
import gzip
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import pyrt  # noqa: E402


class AsciiUrlTest(unittest.TestCase):
    def test_cn_path_encoded(self):
        self.assertEqual(
            pyrt._ascii_url('https://gitee.com/a/raw/哔哩直播.py'),
            'https://gitee.com/a/raw/%E5%93%94%E5%93%A9%E7%9B%B4%E6%92%AD.py',
        )

    def test_existing_percent_kept(self):
        u = 'https://a.com/x/%E5%A5%87.js'
        self.assertEqual(pyrt._ascii_url(u), u)

    def test_query_cn_encoded(self):
        self.assertEqual(
            pyrt._ascii_url('https://a.com/x.js?n=中&k=%20'),
            'https://a.com/x.js?n=%E4%B8%AD&k=%20',
        )


class GunzipTest(unittest.TestCase):
    def _tmp(self, data):
        fd, p = tempfile.mkstemp()
        with os.fdopen(fd, 'wb') as f:
            f.write(data)
        self.addCleanup(os.unlink, p)
        return p

    def test_gzip_body_is_decompressed(self):
        p = self._tmp(gzip.compress(b'# -*- coding: utf-8 -*-\n'))
        pyrt._gunzip_in_place(p)
        with open(p, 'rb') as f:
            self.assertEqual(f.read(), b'# -*- coding: utf-8 -*-\n')

    def test_plain_body_untouched(self):
        p = self._tmp(b'print(1)\n')
        pyrt._gunzip_in_place(p)
        with open(p, 'rb') as f:
            self.assertEqual(f.read(), b'print(1)\n')


if __name__ == '__main__':
    unittest.main()
