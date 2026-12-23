"""The installed app's shortcuts (web/y/manifest.webmanifest) open a page on a fresh load (#491).

Each shortcut URL has to be a route of web/y/main.js and a page path of the example web servers (the Caddyfiles'
@page matcher, nginx's page location), or the shortcut lands on the TubeHaus server instead of the app.
"""
import fnmatch
import json
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent


def read(p):
    return (ROOT / p).read_text(encoding="utf-8")


class Shortcuts(unittest.TestCase):
    def setUp(self):
        self.paths = [s["url"].split("?")[0] for s in json.loads(read("web/y/manifest.webmanifest"))["shortcuts"]]

    def test_music(self):
        self.assertIn("/feed/music", self.paths)

    def test_app_route(self):
        routes = [re.compile(m) for m in re.findall(r"^\s*\[/(\^\\/.*?\$)/,", read("web/y/main.js"), re.M)]
        self.assertGreater(len(routes), 10)
        for p in self.paths:
            self.assertTrue(any(r.match(p) for r in routes), p)

    def test_caddy_page(self):
        for f in ("deploy/Caddyfile.example", "deploy/Caddyfile.docker", "deploy/Caddyfile.public"):
            page = re.search(r"@page \{(.*?)\n\t\}", read(f), re.S)
            self.assertIsNotNone(page, f)
            yes = re.search(r"^\s*path (.+)$", page.group(1), re.M)
            no = re.search(r"^\s*not path (.+)$", page.group(1), re.M)
            self.assertIsNotNone(yes, f)
            self.assertIsNotNone(no, f)
            yes, no = yes.group(1).split(), no.group(1).split()
            for p in self.paths:
                ok = any(fnmatch.fnmatchcase(p, g) for g in yes) and not any(fnmatch.fnmatchcase(p, g) for g in no)
                self.assertTrue(ok, f"{f}: {p}")

    def test_nginx_page(self):
        loc = re.search(r"location ~ (\^/\(\?:\$\|watch.*?\)\$) \{", read("deploy/nginx.conf.example"))
        self.assertIsNotNone(loc, "deploy/nginx.conf.example")
        loc = re.compile(loc.group(1))
        for p in self.paths:
            self.assertTrue(loc.match(p), p)


if __name__ == "__main__":
    unittest.main()
