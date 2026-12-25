#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Tests the quota functions of the helper in manifests/prod_octavia_cluster.scala (orphera-octavia-api): the helper's
Python text is taken from the manifest and the functions run against stand-ins for Neutron and Nova. Provoked failures
are captured and asserted here.

    python3 utils/test-octavia-quotas.py
"""
import os
import re
import subprocess
import sys
import tempfile

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
scala = open(root + "/manifests/prod_octavia_cluster.scala").read()
m = re.search(r'private val apiHelperPython =\s+"""(.*?)\n"""\n', scala, re.S)  # ends at a lone """ line
text = m.group(1) + "\n"
passes = fails = 0


def check(what, ok, detail=""):
    global passes, fails
    if ok:
        passes += 1
    else:
        fails += 1
        print("FAIL: %s %s" % (what, detail))


# the helper compiles as Python
d = tempfile.mkdtemp()
open(d + "/helper.py", "w").write(text)
r = subprocess.run([sys.executable, "-m", "py_compile", d + "/helper.py"], capture_output=True, text=True)
check("the helper's text is valid Python", r.returncode == 0, r.stderr)

# the functions, without the part that reads the settings and signs in
ns = {}
src = text[text.index("SERVICE_QUOTAS = ("):text.index("def plumbing():")]


def die(msg):
    raise SystemExit(msg)


ns.update(die=die)
exec(src, ns)


class Cloud:
    """Stand-ins for the quota calls of Neutron (cl.n) and Nova (cl.c)."""

    def __init__(self, neutron, nova, fail=None):
        self.q = {"neutron": {"quota": dict(neutron)}, "nova": {"quota_set": dict(nova)}}
        self.puts = []
        self.fail = fail

    def call(self, which, method, path, body=None):
        if self.fail == (which, method):
            return 500, {"error": "stand-in"}, {}
        key = "quota" if which == "neutron" else "quota_set"
        if method == "GET":
            return 200, {key: dict(self.q[which][key], id="p1")}, {}
        self.puts.append((which, path, body))
        self.q[which][key].update(body[key])
        return 200, {key: self.q[which][key]}, {}

    def n(self, method, path, body=None):
        return self.call("neutron", method, path, body)

    def c(self, method, path, body=None):
        return self.call("nova", method, path, body)


DEFAULT_N = {"security_group": 10, "security_group_rule": 100, "port": 500}
DEFAULT_V = {"instances": 10, "cores": 20, "ram": 51200}

cl = Cloud(DEFAULT_N, DEFAULT_V)
short = ns["quotas_short"](cl, "p1")
check("the default quotas are short, and each is named", len(short) == 6 and "neutron security_group is 10, wanted 200" in short, short)
import io, contextlib
out = io.StringIO()
with contextlib.redirect_stdout(out):
    ns["ensure_quotas"](cl, "p1")
check("ensure_quotas sets them with one PUT to each service", [(w, p) for w, p, _ in cl.puts] == [("neutron", "/quotas/p1"), ("nova", "/os-quota-sets/p1")], cl.puts)
check("the PUT body names the quota under its key", cl.puts[0][2] == {"quota": {"security_group": 200, "security_group_rule": 4000, "port": 1000}}
      and cl.puts[1][2] == {"quota_set": {"instances": 200, "cores": 200, "ram": 204800}}, cl.puts)
check("then nothing is short, and it says what it set", ns["quotas_short"](cl, "p1") == [] and "security_group 200" in out.getvalue(), out.getvalue())
cl.puts.clear()
with contextlib.redirect_stdout(io.StringIO()):
    ns["ensure_quotas"](cl, "p1")
check("a second run changes nothing", cl.puts == [], cl.puts)

cl = Cloud({"security_group": 500, "security_group_rule": -1, "port": 50}, {"instances": -1, "cores": 1000, "ram": 204800})
short = ns["quotas_short"](cl, "p1")
check("a larger limit or -1 is not short; a smaller one is", short == ["neutron port is 50, wanted 1000"], short)
with contextlib.redirect_stdout(io.StringIO()):
    ns["ensure_quotas"](cl, "p1")
check("only the short one is changed, and the larger ones are left", cl.puts == [("neutron", "/quotas/p1", {"quota": {"port": 1000}})]
      and cl.q["neutron"]["quota"]["security_group"] == 500 and cl.q["neutron"]["quota"]["security_group_rule"] == -1, cl.puts)

for fail in (("neutron", "GET"), ("nova", "GET")):
    cl = Cloud(DEFAULT_N, DEFAULT_V, fail)
    try:
        ns["quotas_short"](cl, "p1")
        got = "no error"
    except SystemExit as e:
        got = str(e)
    check("a failing GET (%s) stops with the status" % fail[0], "HTTP 500" in got and fail[0] in got, got)
cl = Cloud(DEFAULT_N, DEFAULT_V, ("nova", "PUT"))
try:
    with contextlib.redirect_stdout(io.StringIO()):
        ns["ensure_quotas"](cl, "p1")
    got = "no error"
except SystemExit as e:
    got = str(e)
check("a failing PUT stops with the status", "setting the nova quotas" in got and "HTTP 500" in got, got)

# plumbing calls ensure_quotas on the writer only, and plumbing-ok checks them on the writer only
body = text[text.index("def plumbing():"):]
plumb, rest = body.split("def wait_hm():", 1)
ok_fn = rest[rest.index("def plumbing_ok():"):rest.index("def ", rest.index("def plumbing_ok():") + 5)]
check("plumbing makes the quotas on the writer only", re.search(r"if WRITER:\n        ensure_quotas\(cl, pid\)", plumb) is not None)
check("plumbing-ok checks the quotas on the writer only", re.search(r"if WRITER:\n        short = quotas_short\(cl, pid\)", ok_fn) is not None)

print("test-octavia-quotas: %s" % ("all %d checks passed" % passes if not fails else "%d of %d checks FAILED" % (fails, passes + fails)))
sys.exit(1 if fails else 0)
