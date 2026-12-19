"""Behind another reverse proxy, the docker stack must still see each visitor's own address.

The chain is: visitor -> (Cloudflare) -> your own proxy (nginx, Traefik, another Caddy) -> the stack's Caddy
(deploy/Caddyfile.docker) -> the TubeHaus server. Caddy only passes an incoming X-Forwarded-For on when the
request comes from one of its trusted_proxies; otherwise it replaces the header with the address of whoever
connected to it, which is your proxy. Without a setting for that, every visitor looks like your proxy to the
server, and they all share one set of sign-in and rate limits.

TUBEHAUS_TRUSTED_PROXIES (empty by default, so nothing changes for anyone who doesn't set it) fills Caddy's
trusted_proxies; TUBEHAUS_PUBLIC_PROXIES passes HT_PUBLIC_PROXIES to the server for proxies with public
addresses (Cloudflare) further out. Standard library only, like the rest of the tests. The `caddy adapt` checks
run when a caddy binary is on PATH (or in $CADDY), and are skipped otherwise.
"""
import importlib.util
import json
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
CADDYFILE = ROOT / "deploy" / "Caddyfile.docker"
COMPOSE = ROOT / "docker-compose.yml"


def global_block(text):
    """the Caddyfile's global options block: the first { ... } that starts a line, braces balanced"""
    start = re.search(r"^\{\s*$", text, re.M)
    assert start, "no global options block"
    depth, i = 0, start.start()
    for j in range(i, len(text)):
        if text[j] == "{":
            depth += 1
        elif text[j] == "}":
            depth -= 1
            if depth == 0:
                return text[i:j + 1]
    raise AssertionError("global options block never closes")


def service_env(service):
    """{name: value as written} for one service's environment: block in docker-compose.yml"""
    out, in_service, inside = {}, False, False
    for line in COMPOSE.read_text(encoding="utf-8").splitlines():
        if re.match(r"^  %s:\s*$" % re.escape(service), line):
            in_service = True
            continue
        if in_service and re.match(r"^  \S", line):
            break
        if not in_service:
            continue
        if re.match(r"^    environment:\s*$", line):
            inside = True
            continue
        if inside:
            m = re.match(r"^      ([A-Z0-9_]+):\s*(.*?)\s*(#.*)?$", line)
            if m:
                out[m.group(1)] = m.group(2)
            elif re.match(r"^    \S", line):
                break
    return out


class CaddyfileTrustsConfiguredProxies(unittest.TestCase):
    def test_global_servers_block_takes_trusted_proxies_from_the_environment(self):
        g = global_block(CADDYFILE.read_text(encoding="utf-8"))
        self.assertRegex(g, r"servers\s*\{[^}]*trusted_proxies\s+static\s+\{\$TUBEHAUS_TRUSTED_PROXIES\}",
                         "deploy/Caddyfile.docker: no trusted_proxies from TUBEHAUS_TRUSTED_PROXIES")

    def test_the_setting_has_no_default(self):
        # a default would trust someone nobody chose: {$TUBEHAUS_TRUSTED_PROXIES:private_ranges} would let anyone
        # on the home network write any address, so empty (trust nobody, as before) is the only safe default
        self.assertNotRegex(CADDYFILE.read_text(encoding="utf-8"), r"\{\$TUBEHAUS_TRUSTED_PROXIES:")


class ComposePassesTheSettings(unittest.TestCase):
    def test_caddy_gets_trusted_proxies_empty_by_default(self):
        self.assertEqual(service_env("caddy").get("TUBEHAUS_TRUSTED_PROXIES"), "${TUBEHAUS_TRUSTED_PROXIES:-}")

    def test_server_gets_public_proxies_empty_by_default(self):
        # an empty HT_PUBLIC_PROXIES means the server's default (0), see env_int in server/parts/base.py
        self.assertEqual(service_env("tubehaus").get("HT_PUBLIC_PROXIES"), "${TUBEHAUS_PUBLIC_PROXIES:-}")


def flisk_env(app):
    return json.loads((ROOT / "services" / "tubehaus" / app / "service.json").read_text(encoding="utf-8"))["env"]


class FliskManifestsMatchCompose(unittest.TestCase):
    # the optional Flisk files mirror docker-compose.yml: same variables
    def test_caddy(self):
        self.assertEqual(flisk_env("caddy").get("TUBEHAUS_TRUSTED_PROXIES"), "${TUBEHAUS_TRUSTED_PROXIES:-}")

    def test_server(self):
        self.assertEqual(flisk_env("tubehaus").get("HT_PUBLIC_PROXIES"), "${TUBEHAUS_PUBLIC_PROXIES:-}")


def readme_proxy_part():
    text = (ROOT / "docs/reverse-proxy.md").read_text(encoding="utf-8")
    start = text.index("**Tell TubeHaus's Caddy to trust your proxy**")
    return text[start:text.index("\n### ", start)]


class Documented(unittest.TestCase):
    def test_env_example_and_readme_and_image(self):
        for f in (".env.example", "docs/reverse-proxy.md", "Dockerfile.web"):
            self.assertIn("TUBEHAUS_TRUSTED_PROXIES", (ROOT / f).read_text(encoding="utf-8"), f)
        for f in (".env.example", "docs/configuration.md"):
            self.assertIn("TUBEHAUS_PUBLIC_PROXIES", (ROOT / f).read_text(encoding="utf-8"), f)

    def test_public_proxy_count_says_when_it_is_safe(self):
        # counting public hops lets the address before them through, so it is only safe when nobody can reach your
        # proxy except through those hops (ServerReadsTheChain.test_counted_hop_that_can_be_skipped_lets_a_typed_address_in)
        part = readme_proxy_part()
        self.assertIn("firewall", part)
        self.assertIn("firewall", (ROOT / ".env.example").read_text(encoding="utf-8"))

    def test_public_proxy_count_is_about_the_address_caddy_sees(self):
        # your own proxy counts only when it reaches Caddy from a public address
        # (ServerReadsTheChain.test_own_proxy_reaching_caddy_from_a_public_address_counts); one with a public address
        # that reaches Caddy over a private network doesn't (..._over_a_private_network_does_not_count)
        part = readme_proxy_part()
        self.assertRegex(part, r"(?i)reaches TubeHaus's Caddy from a public address")
        self.assertRegex(part, r"(?i)private network[^.]*(?:is|stays) `0`")
        self.assertNotRegex(part, r"(?i)your own proxy with a public address counts")
        env = (ROOT / ".env.example").read_text(encoding="utf-8")
        self.assertIn("reaches TubeHaus's Caddy from a public address", " ".join(l.lstrip("# ") for l in env.splitlines()))


def caddy_bin():
    return os.environ.get("CADDY") or shutil.which("caddy")


@unittest.skipUnless(caddy_bin(), "no caddy binary (set $CADDY or put caddy on PATH)")
class CaddyAdapts(unittest.TestCase):
    def adapt(self, trusted):
        env = {k: v for k, v in os.environ.items() if not k.startswith("TUBEHAUS_")}
        env.update(TUBEHAUS_SITE=":8080", HOME=tempfile.gettempdir())
        if trusted is not None:
            env["TUBEHAUS_TRUSTED_PROXIES"] = trusted
        r = subprocess.run([caddy_bin(), "adapt", "--config", str(CADDYFILE), "--adapter", "caddyfile"],
                           capture_output=True, text=True, env=env, timeout=60)
        self.assertEqual(r.returncode, 0, r.stderr)
        servers = json.loads(r.stdout)["apps"]["http"]["servers"]
        self.assertTrue(servers)
        return [s.get("trusted_proxies") for s in servers.values()]

    def ranges(self, trusted):
        return [(t or {}).get("ranges") or [] for t in self.adapt(trusted)]

    def test_unset_and_empty_trust_nobody(self):
        self.assertEqual(self.ranges(None), [[]])
        self.assertEqual(self.ranges(""), [[]])

    def test_one_or_more_ranges(self):
        self.assertEqual(self.ranges("172.16.0.0/12"), [["172.16.0.0/12"]])
        self.assertEqual(self.ranges("172.16.0.0/12 10.0.0.0/8"), [["172.16.0.0/12", "10.0.0.0/8"]])

    def test_private_ranges_shortcut(self):
        (r,) = self.ranges("private_ranges")
        self.assertIn("192.168.0.0/16", r)
        self.assertIn("10.0.0.0/8", r)


class ServerReadsTheChain(unittest.TestCase):
    """What the TubeHaus server makes of the X-Forwarded-For that the stack's Caddy sends it."""

    @classmethod
    def setUpClass(cls):
        os.environ.setdefault("HT_STATE", tempfile.mkdtemp(prefix="tubehaus-test-"))
        os.environ.setdefault("HT_YT_PROXY", "")
        os.environ.setdefault("HT_WARP_ROTATE", "0")
        spec = importlib.util.spec_from_file_location("tubehaus_server_tp", ROOT / "server" / "tubehaus_server.py")
        cls.ts = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.ts)

    class Fake:
        def __init__(self, xff, peer):
            self.headers = {"X-Forwarded-For": xff} if xff else {}
            self.client_address = (peer, 0)

    def ip(self, xff, public_proxies=0):
        old, self.ts.PUBLIC_PROXIES = self.ts.PUBLIC_PROXIES, public_proxies   # the parts share the module's namespace
        try:
            return self.ts.H.client_ip(self.Fake(xff, "172.18.0.3"))     # the stack's Caddy, on the compose network
        finally:
            self.ts.PUBLIC_PROXIES = old

    def test_untrusted_front_proxy_collapses_every_visitor(self):
        # what happens today: Caddy drops the front proxy's header and writes the front proxy's own address
        self.assertEqual(self.ip("172.18.0.9"), "172.18.0.9")

    def test_trusted_front_proxy_passes_the_visitor_on(self):
        # with TUBEHAUS_TRUSTED_PROXIES covering the front proxy, Caddy appends it to the header it got
        self.assertEqual(self.ip("9.9.9.9, 172.18.0.9"), "9.9.9.9")
        self.assertEqual(self.ip("1.2.3.4, 9.9.9.9, 172.18.0.9"), "9.9.9.9")   # the visitor typed 1.2.3.4 (test addresses like 203.0.113.x count as private)

    def test_cloudflare_in_front_needs_public_proxies(self):
        xff = "9.9.9.9, 104.16.0.1, 172.18.0.9"      # visitor, Cloudflare's edge, the front proxy
        self.assertEqual(self.ip(xff), "104.16.0.1")                     # without it: everyone is one Cloudflare edge
        self.assertEqual(self.ip(xff, public_proxies=1), "9.9.9.9")

    def test_own_proxy_reaching_caddy_from_a_public_address_counts(self):
        xff = "9.9.9.9, 8.8.4.4"                          # visitor, then your own proxy as Caddy saw it: public
        self.assertEqual(self.ip(xff), "8.8.4.4")
        self.assertEqual(self.ip(xff, public_proxies=1), "9.9.9.9")

    def test_own_proxy_over_a_private_network_does_not_count(self):
        # nginx on the host with a public address, but Caddy sees it on Docker's private gateway: 0 is right, and
        # counting it 1 would skip the visitor and believe the 1.2.3.4 they typed
        xff = "1.2.3.4, 9.9.9.9, 172.18.0.1"
        self.assertEqual(self.ip(xff), "9.9.9.9")
        self.assertEqual(self.ip(xff, public_proxies=1), "1.2.3.4")

    def test_counted_hop_that_can_be_skipped_lets_a_typed_address_in(self):
        # Cloudflare counted, but the visitor 9.9.9.9 reaches your proxy directly and types 1.2.3.4: the count skips
        # the visitor's own address and believes the typed one. Hence: only with a firewall that forces Cloudflare.
        self.assertEqual(self.ip("1.2.3.4, 9.9.9.9, 172.18.0.9", public_proxies=1), "1.2.3.4")


if __name__ == "__main__":
    unittest.main()
