#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Tests the two programs embedded in manifests/prod_tempest_account.scala (the Keystone projects and users) and
manifests/prod_tempest_install.scala (quotas, network, router and configuration per project) against fakes of Keystone
and of the openstack client: both accounts are made, a second run changes nothing, what is already there is left
alone, and the two projects' same-named networks and routers are never addressed by name. The Scala around them is not
compiled here (make check-manifests does that). Run from the repository root: make check-tempest"""
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
root = os.path.dirname(here)
fail = 0


def check(msg, cond, detail=""):
    global fail
    if cond:
        print("  ok    " + msg)
    else:
        fail += 1
        print("  FAIL  %s %s" % (msg, detail))


def embedded(path, name):
    text = open(os.path.join(root, "manifests", path)).read()
    m = re.search(r"private val %s: String =\s+\"\"\"(.*?)\"\"\"" % name, text, re.S)
    assert m, "%s not found in %s" % (name, path)
    return m.group(1)


# ---------------------------------------------------------------- the Keystone helper
src = embedded("prod_tempest_account.scala", "helperPython")
scala = open(root + "/manifests/prod_tempest_account.scala").read()
accounts = re.search(r"\.replace\(\s*\"@@ACCOUNTS@@\",\s*accounts\s*\.map", scala)  # whatever layout scalafmt gives it
check("the Scala fills @@ACCOUNTS@@ from its list of accounts", accounts is not None)
for k, v in {"@@KS@@": "'https://ks/v3'", "@@CA@@": "'/nonexistent'", "@@ADMINPW@@": "'adminpw'", "@@USERPW@@": "'userpw'",
             "@@ACCOUNTS@@": "[('tempest', 'tempest', 'member'), ('tempest-alt', 'tempest-alt', 'member'), "
                             "('tempest', 'tempest-member', 'member'), ('tempest-demo', 'tempest-demo', 'member'), "
                             "('tempest', 'tempest-reader', 'reader'), ('tempest-lb-member', 'tempest-lb-member', 'member'), "
                             "('tempest-lb-member2', 'tempest-lb-member2', 'member'), ('tempest-lb-observer', 'tempest-lb-observer', 'reader'), "
                             "('tempest-lb-global-observer', 'tempest-lb-global-observer', 'reader'), "
                             "('tempest-lb-admin', 'tempest-lb-admin', 'admin')]"}.items():
    src = src.replace(k, v)
check("no placeholder is left unfilled in the Keystone helper", "@@" not in src, re.findall(r"@@\w+@@", src))
src = src.replace("CTX = ssl.create_default_context(cafile=CA)", "CTX = None")
d = tempfile.mkdtemp()
open(d + "/helper.py", "w").write(src)
spec = importlib.util.spec_from_file_location("helper", d + "/helper.py")
helper = importlib.util.module_from_spec(spec)
spec.loader.exec_module(helper)


class Keystone:
    def __init__(self):
        self.projects, self.users, self.roles, self.grants, self.calls = {}, {}, {"member": "r-member", "reader": "r-reader", "admin": "r-admin"}, set(), []
        self.n = 0

    def new(self, kind):
        self.n += 1
        return "%s%d" % (kind, self.n)

    def __call__(self, method, path, body=None, token=None):
        self.calls.append((method, path))
        if method == "POST" and path == "/auth/tokens":
            u = body["auth"]["identity"]["password"]["user"]
            proj = body["auth"]["scope"]["project"]["name"]
            if u["name"] == "admin" and u["password"] == "adminpw":
                return 201, {}, {"X-Subject-Token": "admin-token"}
            rec = self.users.get(u["name"])
            pid = self.projects.get(proj)
            if rec and rec["password"] == u["password"] and pid and any(g[:2] == (pid, rec["id"]) for g in self.grants):
                return 201, {}, {"X-Subject-Token": "t-" + u["name"]}
            return 401, {}, {}
        m = re.match(r"/(projects|users|roles)\?name=([\w-]+)", path)
        if method == "GET" and m:
            kind, name = m.groups()
            if kind == "projects":
                items = [{"id": self.projects[name], "name": name}] if name in self.projects else []
            elif kind == "users":
                items = [{"id": self.users[name]["id"], "name": name}] if name in self.users else []
            else:
                items = [{"id": self.roles[name], "name": name}] if name in self.roles else []
            return 200, {kind: items}, {}
        if method == "POST" and path == "/projects":
            pid = self.new("p")
            self.projects[body["project"]["name"]] = pid
            return 201, {"project": {"id": pid}}, {}
        if method == "POST" and path == "/users":
            uid = self.new("u")
            self.users[body["user"]["name"]] = {"id": uid, "password": body["user"]["password"]}
            return 201, {"user": {"id": uid}}, {}
        m = re.match(r"/users/(\w+)$", path)
        if method == "PATCH" and m:
            for rec in self.users.values():
                if rec["id"] == m.group(1):
                    rec["password"] = body["user"]["password"]
            return 200, {}, {}
        m = re.match(r"/projects/(\w+)/users/(\w+)/roles/(.+)$", path)
        if method == "PUT" and m:
            self.grants.add((m.group(1), m.group(2), m.group(3)))
            return 204, {}, {}
        return 404, {"error": path}, {}


def run_helper(ks, cmd):
    import contextlib, io
    helper.call = ks
    try:
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            helper.check() if cmd == "check" else helper.ensure()
    except SystemExit as e:
        return e.code
    return 0


print("Keystone projects and users")
ks = Keystone()
check("with nothing made, check says no", run_helper(ks, "check") == 1)
LB = {"tempest-lb-member", "tempest-lb-member2", "tempest-lb-observer", "tempest-lb-global-observer", "tempest-lb-admin"}
ALL = {"tempest", "tempest-alt", "tempest-member", "tempest-demo", "tempest-reader"} | LB
check("ensure makes the eight projects and the ten users", run_helper(ks, "ensure") == 0
      and set(ks.projects) == {"tempest", "tempest-alt", "tempest-demo"} | LB and set(ks.users) == ALL)
want = {("tempest", "tempest", "r-member"), ("tempest-alt", "tempest-alt", "r-member"), ("tempest", "tempest-member", "r-member"),
        ("tempest-demo", "tempest-demo", "r-member"), ("tempest", "tempest-reader", "r-reader"),
        ("tempest-lb-member", "tempest-lb-member", "r-member"), ("tempest-lb-member2", "tempest-lb-member2", "r-member"),
        ("tempest-lb-observer", "tempest-lb-observer", "r-reader"), ("tempest-lb-global-observer", "tempest-lb-global-observer", "r-reader"),
        ("tempest-lb-admin", "tempest-lb-admin", "r-admin")}
check("each user has its one role (the readers only reader) in its project and in no other",
      {(next(n for n, i in ks.projects.items() if i == g[0]), next(n for n, r in ks.users.items() if r["id"] == g[1]), g[2])
       for g in ks.grants} == want and len(ks.grants) == 10, ks.grants)
check("all users have the one password", {u["password"] for u in ks.users.values()} == {"userpw"})
check("after that, check says yes", run_helper(ks, "check") == 0)
n = len(ks.projects) + len(ks.users)
run_helper(ks, "ensure")
check("a second ensure makes nothing more", len(ks.projects) + len(ks.users) == n and len(ks.grants) == 10)
ks2 = Keystone()
run_helper(ks2, "ensure")
gone = ks2.users.pop("tempest-reader"); ks2.grants = {g for g in ks2.grants if g[1] != gone["id"]}
check("with only the reader user missing, check says no", run_helper(ks2, "check") == 1)
run_helper(ks2, "ensure")
check("ensure then makes just that user", run_helper(ks2, "check") == 0 and set(ks2.users) == ALL and len(ks2.projects) == 8)
shutil.rmtree(d)

# ---------------------------------------------------------------- the fixtures script
print("Fixtures (quotas, network, router, configuration)")
FIX = embedded("prod_tempest_install.scala", "fixturesPython")
T = tempfile.mkdtemp()
for old, new in (("/opt/orphera-tempest", T + "/opt"), ("/var/lib/orphera-tempest", T + "/var"), ("/etc/orphera-tempest/env", T + "/env")):
    FIX = FIX.replace(old, new)
os.makedirs(T + "/opt/venv/bin"); os.makedirs(T + "/var/workspace/etc")
open(T + "/env", "w").write("OS_AUTH_URL=https://ks:5000/v3\nOS_USERNAME=admin\nOS_PASSWORD=ad'min-pw\nOS_PROJECT_NAME=admin\nTEMPEST_PASSWORD=it's-a-pw\n")
open(T + "/fix.py", "w").write(FIX)
open(T + "/var/cirros-0.6.3-x86_64-disk.img", "w").write("x")
FAKE = r'''#!/usr/bin/env python3
import json, os, sys
st_path = os.environ["FAKE_STATE"]
st = json.load(open(st_path))
a = sys.argv[1:]
log = open(os.environ["FAKE_LOG"], "a"); log.write(" ".join(a) + "\n"); log.close()
def save():
    json.dump(st, open(st_path, "w"))
def out(x):
    print(json.dumps(x)); save(); sys.exit(0)
def err(m):
    sys.stderr.write(m + "\n"); sys.exit(1)
def project_of(args):
    return args[args.index("--project") + 1]
def count(kind, name):
    return [o for o in st[kind] if o["name"] == name]
def new(kind, **kw):
    st["n"] += 1
    o = dict(id="%s-%d" % (kind, st["n"]), **kw)
    st[kind].append(o)
    return o
cmd = a[0]
if cmd == "project":
    if a[2] not in st["projects"]: err("No project with a name or ID of '%s' exists." % a[2])
    out({"id": "proj-" + a[2]})
if cmd == "extension": out([{"Alias": "router"}, {"Alias": "security-group"}])
if cmd == "quota":
    if a[1] == "show":
        q = st["quotas"].setdefault(a[2], {"instances": 10, "cores": 20, "ram": 51200, "volumes": 10, "gigabytes": 1000, "snapshots": 10, "backups": 10,
            "floating-ips": 50, "networks": 100, "subnets": 100, "ports": 500, "routers": 10, "secgroups": 10, "secgroup-rules": 100})
        out([{"Resource": k, "Limit": v} for k, v in q.items()])
    q = st["quotas"].setdefault(a[-1], {})
    i = 2
    while i < len(a) - 1:
        q[a[i].lstrip("-")] = int(a[i + 1]); i += 2
    save(); sys.exit(0)
if cmd in ("flavor", "image"):
    if a[1] == "show":
        o = [x for x in st[cmd] if x == a[2]]
        if not o: err("not found")
        out({"id": cmd + "-" + a[2]})
    st[cmd].append(a[-3] if a[-2] == "-f" else a[-1]); out({"id": "x"})
if cmd == "network" and a[1] == "show": out({"id": "ext-1"})
if cmd == "coe":
    if a[:4] != ["coe", "cluster", "template", "show"]: err("fake openstack: unhandled " + " ".join(a))
    if a[4] not in st.get("templates", []): err("Cluster template %s could not be found (HTTP 404)" % a[4])
    out({"uuid": "tpl-uuid-1", "name": a[4], "image_id": "img-k8s", "external_network_id": "ext-net-1", "flavor_id": "orphera.k8s",
         "master_flavor_id": "orphera.k8s", "dns_nameserver": "10.10.1.5", "coe": "kubernetes", "network_driver": "calico", "labels": {}})
if cmd in ("network", "subnet", "router") and a[1] == "list":
    p = project_of(a)
    out([{"ID": o["id"], "Name": o["name"]} for o in st[cmd] if o["project"] == p])
if cmd == "network" and a[1] == "create":
    out(new("network", name=a[-3], project=project_of(a)))
if cmd == "subnet" and a[1] == "create":
    net = a[a.index("--network") + 1]
    if not [n for n in st["network"] if n["id"] == net]: err("network %s: not found by id (names are ambiguous here)" % net)
    out(new("subnet", name=a[-3], project=project_of(a), network=net))
if cmd == "router":
    if a[1] == "create": out(new("router", name=a[-3], project=project_of(a), gw=None, ports=[]))
    if a[1] == "show":
        r = [x for x in st["router"] if x["id"] == a[2]]
        if not r:
            if len(count("router", a[2])) > 1: err("More than one router exists with the name '%s'." % a[2])
            err("router not found")
        out({"id": r[0]["id"], "name": r[0]["name"], "external_gateway_info": json.dumps({"network_id": "ext-1"}) if r[0]["gw"] else None})
    if a[1] == "set":
        r = [x for x in st["router"] if x["id"] == a[-1]]
        if not r: err("router %s: not found by id" % a[-1])
        r[0]["gw"] = a[3]; save(); sys.exit(0)
    if a[1] == "add":
        r = [x for x in st["router"] if x["id"] == a[3]]
        if not r or not [s for s in st["subnet"] if s["id"] == a[4]]: err("router or subnet not found by id")
        r[0]["ports"].append(a[4]); save(); sys.exit(0)
if cmd == "port":
    r = [x for x in st["router"] if x["id"] == a[a.index("--router") + 1]]
    if not r: err("router not found by id")
    out([{"Fixed IP Addresses": "ip_address='10.99.0.1', subnet_id='%s'" % s} for s in r[0]["ports"]])
err("fake openstack: unhandled " + " ".join(a))
'''
open(T + "/opt/venv/bin/openstack", "w").write(FAKE)
os.chmod(T + "/opt/venv/bin/openstack", 0o755)


def fresh(projects, prepared=()):
    st = {"n": 0, "projects": list(projects), "quotas": {}, "flavor": [], "image": [], "network": [], "subnet": [], "router": []}
    json.dump(st, open(T + "/state.json", "w"))


def fix(cmd):
    env = dict(os.environ, FAKE_STATE=T + "/state.json", FAKE_LOG=T + "/log")
    p = subprocess.run([sys.executable, T + "/fix.py", cmd], capture_output=True, text=True, env=env)
    return p.returncode, p.stdout, p.stderr


def state():
    return json.load(open(T + "/state.json"))


fresh(["tempest", "tempest-alt", "tempest-demo"])
c, o, e = fix("check")
check("check on an empty cloud says no, quietly", c == 1 and o == "" and e == "", o + e)
c, o, e = fix("ensure")
st = state()
check("ensure succeeds on an empty cloud", c == 0, o + e)
check("each project has its own network, subnet and router of the same names",
      {(n["project"], n["name"]) for n in st["network"]} == {("tempest", "tempest-net"), ("tempest-alt", "tempest-net")}
      and {(n["project"], n["name"]) for n in st["subnet"]} == {("tempest", "tempest-subnet"), ("tempest-alt", "tempest-subnet")}
      and {(n["project"], n["name"]) for n in st["router"]} == {("tempest", "tempest-router"), ("tempest-alt", "tempest-router")}, st)
check("both routers have the gateway and the interface on their own subnet",
      all(r["gw"] and len(r["ports"]) == 1 and [s for s in st["subnet"] if s["id"] == r["ports"][0]][0]["project"] == r["project"] for r in st["router"]), st["router"])
check("both projects got the quotas", all(st["quotas"][p]["volumes"] == 10 and st["quotas"][p]["backups"] == 10 and st["quotas"][p]["secgroup-rules"] == 500
                                           for p in ("tempest", "tempest-alt")), st["quotas"])
acc = open(T + "/var/workspace/etc/accounts.yaml").read()
check("accounts.yaml lists both accounts with the roles member and reader",
      acc.count("- username: tempest\n") == 1 and acc.count("- username: tempest-alt\n") == 1 and acc.count("  - member\n  - reader\n") == 2
      and "project_name: tempest-alt" in acc and acc.count("password: 'it''s-a-pw'") == 2, acc)
check("tempest.conf is there and names the shared network", "fixed_network_name = tempest-net" in open(T + "/var/workspace/etc/tempest.conf").read())
check("after that, check says yes", fix("check")[0] == 0)
open(T + "/log", "w").close()
c, o, e = fix("ensure")
log = open(T + "/log").read()
check("a second ensure makes nothing", c == 0 and "made: nothing" in o, o + e)
check("a second ensure creates and sets nothing", not re.search(r" (create|set|add) ", log.replace("quota show", "")), log)
check("no router, network or subnet is addressed by its name, which two projects share",
      not re.search(r"router (show|set|add subnet) tempest-router|--network tempest-net|port list --router tempest-router", log), log)

# the state the cloud is in today: only the first project is set up, the second exists and is empty
fresh(["tempest", "tempest-alt", "tempest-demo"])
fix("ensure")
st = state()
st["network"] = [n for n in st["network"] if n["project"] == "tempest"]
st["subnet"] = [n for n in st["subnet"] if n["project"] == "tempest"]
st["router"] = [n for n in st["router"] if n["project"] == "tempest"]
st["quotas"].pop("tempest-alt")
json.dump(st, open(T + "/state.json", "w"))
os.remove(T + "/var/workspace/etc/accounts.yaml")
before = json.dumps([st["network"], st["subnet"], st["router"]])
check("with the second project not set up, check says no", fix("check")[0] == 1)
open(T + "/log", "w").close()
c, o, e = fix("ensure")
st = state()
check("ensure sets up the second project and says so", c == 0 and "tempest-alt: network tempest-net" in o and "tempest-alt: router tempest-router" in o
      and "tempest-alt: quotas" in o and "accounts.yaml" in o, o + e)
check("it leaves the first project's network, subnet and router alone", [x for x in json.loads(before)[0]] == [n for n in st["network"] if n["project"] == "tempest"]
      and "tempest: network" not in o and "tempest: router" not in o and "tempest: quotas" not in o, o)
check("then check says yes", fix("check")[0] == 0)

# the Designate directory (etc-admin) has more accounts, and the admin account; the other has neither
adm = open(T + "/var/workspace/etc-admin/accounts.yaml").read()
users = re.findall(r"- username: (\S+)\n  (project_name|project_id): (\S+)\n  password: .*\n  roles:\n((?:  - \S+\n)+)", adm)
got = {u: (k, p, tuple(r.replace("  - ", "").split())) for u, k, p, r in users}
check("etc-admin/accounts.yaml has the two accounts, a member, one more member, a reader (reader role only) and admin; "
      "tempest-alt and tempest-demo by project id (so that only a request for the role alone matches them), the rest by name",
      got == {"tempest": ("project_name", "tempest", ("member",)), "tempest-alt": ("project_id", "proj-tempest-alt", ("member",)),
              "tempest-member": ("project_name", "tempest", ("member",)), "tempest-demo": ("project_id", "proj-tempest-demo", ("member",)),
              "tempest-reader": ("project_name", "tempest", ("reader",)), "admin": ("project_name", "admin", ("admin",))}
      and "password: 'ad''min-pw'" in adm and adm.count("password: 'it''s-a-pw'") == 5, adm)
check("accounts.yaml has the two accounts only, each member and reader, and no admin",
      acc.count("- username: ") == 2 and acc.count("  - member\n  - reader\n") == 2 and "admin" not in acc, acc)
check("etc-admin/tempest.conf points at its own accounts.yaml and is otherwise the same",
      open(T + "/var/workspace/etc-admin/tempest.conf").read().replace("etc-admin/accounts.yaml", "etc/accounts.yaml")
      == open(T + "/var/workspace/etc/tempest.conf").read())

# the Octavia directory (etc-octavia): `tempest` as the primary user (member only), five users of projects of their own, admin
octa = open(T + "/var/workspace/etc-octavia/accounts.yaml").read()
users = re.findall(r"- username: (\S+)\n  (project_name|project_id): (\S+)\n  password: .*\n  roles:\n((?:  - \S+\n)+)", octa)
got = {u: (k, p, tuple(r.replace("  - ", "").split())) for u, k, p, r in users}
check("etc-octavia/accounts.yaml has tempest first (member only), two members, two readers (reader role only) and an administrator, "
      "each in a project of its own, and admin; no tempest-alt",
      [u for u, _, _, _ in users][0] == "tempest" and "tempest-alt" not in got and
      got == {"tempest": ("project_name", "tempest", ("member",)),
              "tempest-lb-member": ("project_name", "tempest-lb-member", ("member",)),
              "tempest-lb-member2": ("project_name", "tempest-lb-member2", ("member",)),
              "tempest-lb-observer": ("project_name", "tempest-lb-observer", ("reader",)),
              "tempest-lb-global-observer": ("project_name", "tempest-lb-global-observer", ("reader",)),
              "tempest-lb-admin": ("project_name", "tempest-lb-admin", ("admin",)),
              "admin": ("project_name", "admin", ("admin",))}
      and octa.count("password: 'it''s-a-pw'") == 6 and "password: 'ad''min-pw'" in octa, octa)
check("each account of etc-octavia is in a different project",
      len({p for _, p, _ in got.values()}) == len(got), got)
check("etc-octavia/tempest.conf points at its own accounts.yaml and is otherwise the same",
      open(T + "/var/workspace/etc-octavia/tempest.conf").read().replace("etc-octavia/accounts.yaml", "etc/accounts.yaml")
      == open(T + "/var/workspace/etc/tempest.conf").read())
conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("tempest.conf has load_balancer = true and the [load_balancer] section without IPv6",
      "load_balancer = true" in conf and "[load_balancer]\ntest_with_ipv6 = false\n" in conf, conf)
check("the other directories do not have the Octavia accounts",
      "tempest-lb" not in acc and "tempest-lb" not in adm)

# the Designate plugin: no [dns] section without the name servers, and one with them
conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("without TEMPEST_DNS_NAMESERVERS tempest.conf has designate = true and no [dns] section",
      "designate = true" in conf and "[dns]" not in conf, conf)
with open(T + "/env", "a") as f:
    f.write("TEMPEST_DNS_NAMESERVERS=10.10.1.20:53,10.10.1.21:53,10.10.1.22:53\n")
c, o, e = fix("ensure")
conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("with it, tempest.conf has [dns] nameservers, and check says yes",
      c == 0 and "[dns]\nnameservers = 10.10.1.20:53,10.10.1.21:53,10.10.1.22:53\n" in conf and fix("check")[0] == 0, o + e + conf)

# the Trove plugin: `trove = true` always, the [database] section only with the datastore version, and a flavor for the resize test
conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("without TEMPEST_TROVE_MYSQL_VERSION tempest.conf has trove = true and no [database] section",
      "trove = true" in conf and "[database]" not in conf, conf)
with open(T + "/env", "a") as f:
    f.write("TEMPEST_TROVE_MYSQL_VERSION=8.0.29\n")
c, o, e = fix("ensure")
conf = open(T + "/var/workspace/etc/tempest.conf").read()
want_db = ("[database]\nenabled_datastores = mysql\ndefault_datastore_versions = mysql:8.0.29\nflavor_id = orphera-trove\n"
           "resize_flavor_id = orphera-trove-resize\nvolume_type = __DEFAULT__\nshared_network = tempest-net\nremove_swift_account = false\n")
check("with it, tempest.conf has the [database] section of the plugin, and check says yes",
      c == 0 and want_db in conf and fix("check")[0] == 0, o + e + conf)
check("the other directories have the same [database] section",
      all(want_db in open(T + "/var/workspace/" + d + "/tempest.conf").read() for d in ("etc-admin", "etc-octavia")))
check("the flavor for the resize test exists once the fixtures are ensured",
      state()["flavor"].count("tempest.trove-resize") == 1, state()["flavor"])
st = state()
st["flavor"].remove("tempest.trove-resize")
json.dump(st, open(T + "/state.json", "w"))
check("with that flavor missing, check says no", fix("check")[0] == 1)
open(T + "/log", "w").close()
c, o, e = fix("ensure")
log = open(T + "/log").read()
check("ensure then makes that flavor and nothing else",
      c == 0 and "flavor tempest.trove-resize" in o and log.count(" create ") == 1
      and "flavor create --id orphera-trove-resize --vcpus 2 --ram 3072 --disk 10 --public tempest.trove-resize -f json" in log, o + e + log)

# the Magnum plugin: `magnum = true` always; the [magnum] section is made from the cluster template, and only with the env variable
conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("without TEMPEST_MAGNUM_TEMPLATE tempest.conf has magnum = true and no [magnum] section",
      "magnum = true" in conf and "[magnum]" not in conf, conf)
with open(T + "/env", "a") as f:
    f.write("TEMPEST_MAGNUM_TEMPLATE=orphera-k8s\n")
fresh(["tempest", "tempest-alt", "tempest-demo"])
c, o, e = fix("check")
check("with the variable and no such cluster template, check says no", c == 1 and o == "" and e == "", o + e)
c, o, e = fix("ensure")
check("ensure then refuses and names the template and what makes it (the failure is provoked and asserted here)",
      c == 1 and "cluster template orphera-k8s" in e and "prod_magnum_cluster.scala" in e and "still missing" in e, o + e)
st = state(); st["templates"] = ["orphera-k8s"]; json.dump(st, open(T + "/state.json", "w"))
c, o, e = fix("ensure")
conf = open(T + "/var/workspace/etc/tempest.conf").read()
want_mg = ("[magnum]\nimage_id = img-k8s\nnic_id = ext-net-1\nflavor_id = orphera.k8s\nmaster_flavor_id = orphera.k8s\n"
           "dns_nameserver = 10.10.1.5\ncoe = kubernetes\nnetwork_driver = calico\ncluster_template_id = tpl-uuid-1\n"
           "cluster_creation_timeout = 45\ncopy_logs = false\ncopy_logs_success = false\n")
check("with the template, tempest.conf has the [magnum] section made from it, and check says yes",
      c == 0 and want_mg in conf and "magnum = true" in conf and fix("check")[0] == 0, o + e + conf)
check("the other directories have the same [magnum] section",
      all(want_mg in open(T + "/var/workspace/" + d + "/tempest.conf").read() for d in ("etc-admin", "etc-octavia")))

conf = open(T + "/var/workspace/etc/tempest.conf").read()
check("tempest.conf has swift = true and container sync off (the gateway has none), in every directory",
      all("swift = true" in open(T + "/var/workspace/" + d + "/tempest.conf").read()
          and "[object-storage-feature-enabled]\ncontainer_sync = false\n" in open(T + "/var/workspace/" + d + "/tempest.conf").read()
          for d in ("etc", "etc-admin", "etc-octavia")), conf)

# a project that does not exist: the failure is provoked, captured and asserted
fresh(["tempest"])
for f in (T + "/var/workspace/etc/accounts.yaml", T + "/var/workspace/etc/tempest.conf"):
    os.path.exists(f) and os.remove(f)
c, o, e = fix("ensure")
check("a missing second project fails with the client's message, and writes no accounts.yaml",
      c == 1 and "tempest-alt" in e and not os.path.exists(T + "/var/workspace/etc/accounts.yaml"), o + e)
# the wrapper: which configuration directory and which tests each verb selects
print("The orphera-tempest wrapper")
W = tempfile.mkdtemp()
ws, venv = W + "/ws", W + "/venv"
os.makedirs(ws); os.makedirs(venv + "/bin")
scala_text = open(root + "/manifests/prod_tempest_install.scala").read()
m = re.search(r'private val wrapperText: String =\s+s"""(.*?)""".stripMargin', scala_text, re.S)
check("the wrapper's text is in the manifest", m is not None)
text = re.sub(r"(?m)^\s*\|", "", m.group(1))  # stripMargin
text = text.replace("$workspace", ws).replace("$venv", venv).replace("$$", "$").replace("\\\\", "\\").replace("/etc/orphera-tempest/env", W + "/env")  # the s interpolator
open(W + "/orphera-tempest", "w").write(text)
os.chmod(W + "/orphera-tempest", 0o755)
open(ws + "/.stestr.conf", "w").write("x")
open(venv + "/bin/tempest", "w").write('#!/bin/sh\necho "dir=$TEMPEST_CONFIG_DIR"\nfor a in "$@"; do echo "arg=$a"; done\n')
os.chmod(venv + "/bin/tempest", 0o755)
open(W + "/env", "w").write("TEMPEST_PASSWORD='tp-secret'\n")
open(venv + "/bin/openstack", "w").write('#!/bin/sh\necho "$OS_USERNAME $OS_PROJECT_NAME $OS_PASSWORD: $*" >> ' + W + '/os.log\nexit 1\n')  # fails: the wrapper must go on
os.chmod(venv + "/bin/openstack", 0o755)


def wrapper(*args):
    p = subprocess.run([W + "/orphera-tempest"] + list(args), capture_output=True, text=True)
    lines = p.stdout.splitlines()
    return p.returncode, lines[0][4:] if lines else "", [l[4:] for l in lines[1:]]


c, d, a = wrapper("smoke")
check("smoke runs the smoke tests of Tempest itself, not those of the plugins (which ask for accounts etc does not have)",
      c == 0 and d == ws + "/etc" and a == ["run", "--smoke", "--exclude-regex", r"^(designate|octavia|trove|magnum)_tempest_plugin\.", "--concurrency", "1"], (d, a))
check("the exclusion matches the plugins' tests and not Tempest's",
      re.search(a[3], "octavia_tempest_plugin.tests.scenario.v2.test_traffic_ops.X.test[smoke]") and re.search(a[3], "designate_tempest_plugin.tests.api.v2.t")
      and re.search(a[3], "trove_tempest_plugin.tests.scenario.test_instance_basic.TestInstanceBasicMySQL.test_database_access")
      and re.search(a[3], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_list_sign_delete_clusters")
      and not re.search(a[3], "tempest.api.compute.servers.test_x.X.test[id-1,smoke]"), a)
c, d, a = wrapper("designate")
check("designate uses etc-admin and the Designate API tests", d == ws + "/etc-admin" and a[-2:] == ["--regex", r"^designate_tempest_plugin\.tests\.api\."], (d, a))
c, d, a = wrapper("octavia")
check("octavia uses etc-octavia, one test at a time, and all the Octavia API tests",
      d == ws + "/etc-octavia" and a == ["run", "--concurrency", "1", "--regex", r"^octavia_tempest_plugin\.tests\.api\."], (d, a))
c, d, a = wrapper("octavia", "test_flavor")
check("octavia with a word narrows the tests to those whose name contains it",
      d == ws + "/etc-octavia" and a[-2:] == ["--regex", r"^octavia_tempest_plugin\.tests\.api\..*test_flavor"], (d, a))
c, d, a = wrapper("octavia", "--subunit")
check("octavia with an option and no word keeps all the tests and passes the option on",
      a == ["run", "--concurrency", "1", "--regex", r"^octavia_tempest_plugin\.tests\.api\.", "--subunit"], a)
c, d, a = wrapper("trove")
check("trove uses etc-admin (the classes ask for the admin account), one test at a time, the plugin's scenario tests without "
      "backup, Cinder backup and replication",
      d == ws + "/etc-admin" and a[:5] == ["run", "--concurrency", "1", "--regex", r"^trove_tempest_plugin\.tests\.scenario\."]
      and a[5] == "--exclude-regex" and len(a) == 7, (d, a))
ex = a[6]
ids = {"backup": "trove_tempest_plugin.tests.scenario.test_backup.TestBackupMySQL.test_backup_full",
       "backup (incremental, PostgreSQL)": "trove_tempest_plugin.tests.scenario.test_backup.TestBackupPostgreSQL.test_backup_incremental",
       "cinder backup": "trove_tempest_plugin.tests.scenario.test_cinder_backup.TestCinderBakcupMySQL.test_backup_cinder",
       "replication": "trove_tempest_plugin.tests.scenario.test_replication.TestReplicationMySQL.test_replication"}
kept = {"basic": "trove_tempest_plugin.tests.scenario.test_instance_basic.TestInstanceBasicMySQL.test_configuration",
        "actions": "trove_tempest_plugin.tests.scenario.test_instance_actions.TestInstanceActionsMySQL.test_resize",
        "update access": "trove_tempest_plugin.tests.scenario.test_instance_update_access.TestInstanceUpdateAccessMySQL.test_instance_update_access"}
check("the exclusion matches the backup, Cinder backup and replication tests", all(re.search(ex, v) for v in ids.values()),
      [k for k, v in ids.items() if not re.search(ex, v)])
check("and none of the basic, actions and update access tests", not any(re.search(ex, v) for v in kept.values()),
      [k for k, v in kept.items() if re.search(ex, v)])
check("every test it runs is under the regex", all(re.search(a[4], v) for v in kept.values()))
c, d, a = wrapper("trove", "test_resize")
check("trove with a word narrows the tests to those whose name contains it, and keeps the exclusion",
      d == ws + "/etc-admin" and a[3:5] == ["--regex", r"^trove_tempest_plugin\.tests\.scenario\..*test_resize"] and "--exclude-regex" in a, (d, a))
c, d, a = wrapper("trove", "--subunit")
check("trove with an option and no word keeps all the tests and passes the option on",
      a[3:5] == ["--regex", r"^trove_tempest_plugin\.tests\.scenario\."] and a[-1] == "--subunit", a)
c, d, a = wrapper("magnum")
check("magnum uses etc-admin, one test at a time, and all the Magnum API tests",
      d == ws + "/etc-admin" and a == ["run", "--concurrency", "1", "--regex", r"^magnum_tempest_plugin\.tests\.api\.", "--exclude-regex", r"\.test_create_cluster_with_zero_nodes(\[|$)"], (d, a))
check("magnum makes /tmp/magnum-nodes, which the cluster test writes to, and leaves out the zero-nodes test only",
      os.path.isdir("/tmp/magnum-nodes") and re.search(a[-1], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_cluster_with_zero_nodes")
      and not re.search(a[-1], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_cluster_with_zero_masters")
      and re.search(a[-1], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_cluster_with_zero_nodes[id-6201ac61,positive,slow]")
      and not re.search(a[-1], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_cluster_with_zero_masters[id-1,negative]")
      and not re.search(a[-1], "magnum_tempest_plugin.tests.api.v1.test_cluster.ClusterTest.test_create_list_sign_delete_clusters[id-82bd,positive,slow]"), a)
check("magnum deletes the key pair magnum-test as the tempest user first (the plugin deletes it when it finds it, so every second run fails), "
      "and goes on when there is none",
      open(W + "/os.log").read().splitlines()[0] == "tempest tempest tp-secret: keypair delete magnum-test" and c == 0, open(W + "/os.log").read())
c, d, a = wrapper("magnum", "ClusterTemplateTest")
check("magnum with a word narrows the tests to those whose name contains it",
      d == ws + "/etc-admin" and a[-4:-2] == ["--regex", r"^magnum_tempest_plugin\.tests\.api\..*ClusterTemplateTest"], (d, a))
c, d, a = wrapper("magnum", "--subunit")
check("magnum with an option and no word keeps all the tests and passes the option on",
      a == ["run", "--concurrency", "1", "--regex", r"^magnum_tempest_plugin\.tests\.api\.", "--exclude-regex", r"\.test_create_cluster_with_zero_nodes(\[|$)", "--subunit"], a)
c, d, a = wrapper("swift")
check("swift uses the normal configuration, one test at a time, and Tempest's object storage API tests",
      d == ws + "/etc" and a == ["run", "--concurrency", "1", "--regex", r"^tempest\.api\.object_storage\.", "--exclude-regex", r"\.(test_list_no_account_metadata|test_list_containers_with_non_authorized_user|test_create_container_metadata_(exceeds_overall_metadata_count|name_exceeds_max_length|value_exceeds_max_length)|test_versioned_container)(\[|$)|\.test_container_sync_middleware\."], (d, a))
OS = "tempest.api.object_storage."
gone = ["test_account_services.AccountTest.test_list_no_account_metadata[id-b904]", "test_account_services_negative.AccountNegativeTest.test_list_containers_with_non_authorized_user[id-070e,negative]",
        "test_container_services_negative.ContainerNegativeTest.test_create_container_metadata_exceeds_overall_metadata_count[id-ac66,negative]",
        "test_container_services_negative.ContainerNegativeTest.test_create_container_metadata_name_exceeds_max_length[id-41e6,negative]",
        "test_container_services_negative.ContainerNegativeTest.test_create_container_metadata_value_exceeds_max_length[id-81e3,negative]",
        "test_container_sync_middleware.ContainerSyncMiddlewareTest.test_container_synchronization[id-ea46,slow]", "test_object_version.ContainerTest.test_versioned_container[id-a151]"]
kept = ["test_account_services.AccountTest.test_list_account_metadata[id-1]", "test_account_services.AccountTest.test_list_no_containers[id-2]",
        "test_account_services_negative.AccountNegativeTest.test_list_containers_with_invalid_token[id-3,negative]",
        "test_container_services_negative.ContainerNegativeTest.test_create_container_name_exceeds_max_length[id-4,negative]",
        "test_container_services.ContainerTest.test_create_container_with_metadata_key[id-5]", "test_container_sync.ContainerSyncTest.test_container_synchronization[id-6]",
        "test_object_version.ContainerTest.test_versioned_container_object[id-7]"]
check("swift leaves out exactly the seven tests the gateway answers differently",
      all(re.search(a[-1], OS + g) for g in gone) and not any(re.search(a[-1], OS + k) for k in kept),
      [g for g in gone if not re.search(a[-1], OS + g)] + [k for k in kept if re.search(a[-1], OS + k)])
check("the regex of swift matches those tests and not the compute tests",
      re.search(a[4], "tempest.api.object_storage.test_object_services.ObjectTest.test_create_object[id-1,smoke]")
      and not re.search(a[4], "tempest.api.compute.servers.test_x.X.test"), a)
c, d, a = wrapper("swift", "test_container_services")
check("swift with a word narrows the tests to those whose name contains it",
      d == ws + "/etc" and a[-4:-2] == ["--regex", r"^tempest\.api\.object_storage\..*test_container_services"], (d, a))
c, d, a = wrapper("swift", "--subunit")
check("swift with an option and no word keeps all the tests and passes the option on",
      a == ["run", "--concurrency", "1", "--regex", r"^tempest\.api\.object_storage\.", "--exclude-regex", r"\.(test_list_no_account_metadata|test_list_containers_with_non_authorized_user|test_create_container_metadata_(exceeds_overall_metadata_count|name_exceeds_max_length|value_exceeds_max_length)|test_versioned_container)(\[|$)|\.test_container_sync_middleware\.", "--subunit"], a)
c, d, a = wrapper("run", "--regex", "tempest.api.compute")
check("anything else goes to tempest as given, with the normal configuration", d == ws + "/etc" and a == ["run", "--regex", "tempest.api.compute"], (d, a))
shutil.rmtree(W)

shutil.rmtree(T)

print("all passed" if not fail else "%d FAILED" % fail)
sys.exit(1 if fail else 0)
