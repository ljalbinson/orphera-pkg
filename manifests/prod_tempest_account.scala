// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// The Keystone project and user that Tempest runs as on the prod cloud, as a declarative description (OrpheraApply).
// Tempest creates and deletes real servers, networks, volumes and images, so on the prod cloud it runs in a project of
// its own, as a user that is not an administrator, never as `admin`, except for the one account the Octavia plugin needs (below). This makes eight
// projects and ten users, and nothing else: `tempest`, `tempest-alt` and `tempest-demo`, each with a user of the same name and the role `member` in
// its project (`tempest` is the account Tempest uses; `tempest-alt` is the second account some test classes ask for:
// Tempest hands out one pre-provisioned account per request; `tempest-demo` is a third project, which the Designate
// plugin shares a zone with, and a zone cannot be shared with its own project); and, in the project `tempest`,
// `tempest-member` (role `member`) and `tempest-reader` (role `reader` only), which the Designate plugin's classes ask
// for as a project member and a project reader next to the primary user. The Octavia plugin asks for five more accounts,
// each in a project of its own, named like the user: `tempest-lb-member` and `tempest-lb-member2` (role `member`),
// `tempest-lb-observer` and `tempest-lb-global-observer` (role `reader` only) and `tempest-lb-admin` (role `admin`). The
// last one is an administrator of the whole cloud, because Keystone here does not limit the role `admin` to a project:
// the plugin's classes ask for an administrator besides the one it uses for Nova and Neutron, and Tempest hands out one
// account per request. Only `orphera-tempest octavia` signs in as it. All users have the one password
// prod/tempest/password. Quotas for the projects and the Tempest installation come next.
//
//   orphera secrets generate prod/tempest/password
//   orphera apply manifests/prod_tempest_account.scala --check
//   orphera apply manifests/prod_tempest_account.scala
//
// A second run changes nothing. If the secret prod/tempest/password is changed, the next run sets the user's password to
// it. The description runs on the first prod control node only, which reaches Keystone through the VIP like the other
// prod descriptions, with the prod CA from the secret store (prod/keystone/ca-crt).
//
// It does not remove the project or the user, and it does not touch any other project. To remove them, use the
// OpenStack client as admin: `openstack user delete tempest tempest-alt tempest-member tempest-demo tempest-reader tempest-lb-member
// tempest-lb-member2 tempest-lb-observer tempest-lb-global-observer tempest-lb-admin` and `openstack project delete tempest
// tempest-alt tempest-demo tempest-lb-member tempest-lb-member2 tempest-lb-observer tempest-lb-global-observer tempest-lb-admin`, after the resources the projects own have been deleted.
//
// Prerequisites, not checked here: the prod Keystone (prod_keystone_cluster.scala, secrets from
// utils/prod-keystone-secrets.sh). Not compiled or run where this was written.
object prod_tempest_account extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env. */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def keystonePort: Int = site.int("PROD_PORT_KEYSTONE", 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def keystoneUrl: String = s"https://$vip:$keystonePort"
  import Resources.*

  override def nodes: List[String] = ProdSite.controlNodes.map(_._1).take(1)

  private val adminPassword = Secrets.secret("prod/keystone/admin")
  private val tempestPassword = Secrets.secret("prod/tempest/password")

  // The prod CA, as utils/prod-keystone-secrets.sh stores it (one line with a literal \n per newline). A name never
  // stored would be made up as a random password, so the text is checked.
  private val caText: String =
    val text = Secrets.get("prod/keystone/ca-crt").replace("\\n", "\n")
    require(
      text.startsWith("-----BEGIN CERTIFICATE-----"),
      "secret prod/keystone/ca-crt is not what utils/prod-keystone-secrets.sh stores: run it first"
    )
    text

  private val dir = "/etc/orphera-tempest"
  private val caPath = s"$dir/ca.crt"
  private val helperPath = "/usr/local/sbin/orphera-tempest-account"
  private val present = s"$helperPath check >/dev/null 2>&1"

  // (project, user, role): all but two users are named like their projects; those two are users of `tempest`
  private val accounts = List(
    ("tempest", "tempest", "member"),
    ("tempest-alt", "tempest-alt", "member"),
    ("tempest", "tempest-member", "member"),
    ("tempest-demo", "tempest-demo", "member"),
    ("tempest", "tempest-reader", "reader"),
    ("tempest-lb-member", "tempest-lb-member", "member"),
    ("tempest-lb-member2", "tempest-lb-member2", "member"),
    ("tempest-lb-observer", "tempest-lb-observer", "reader"),
    ("tempest-lb-global-observer", "tempest-lb-global-observer", "reader"),
    ("tempest-lb-admin", "tempest-lb-admin", "admin")
  )
  private val projectList = accounts.map(_._1).distinct.mkString(", ")

  private def pyString(s: String): String =
    "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"

  private val helperPython: String =
    """#!/usr/bin/python3
# Makes and checks the Keystone project and user Tempest runs as (written by Orphera).
#   check   exit 0 when every user can get a token scoped to its project, else 1, quietly
#   ensure  make the projects, the users (with their password) and the role assignments
import json, ssl, sys, urllib.error, urllib.request

KS = @@KS@@
CA = @@CA@@
ADMIN_PW = @@ADMINPW@@
ACCOUNTS = @@ACCOUNTS@@  # (project, user, role)
USER_PW = @@USERPW@@
CTX = ssl.create_default_context(cafile=CA)


def call(method, path, body=None, token=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(KS + path, data=data, method=method)
    req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('X-Auth-Token', token)
    try:
        r = urllib.request.urlopen(req, context=CTX, timeout=60)
        status, text, headers = r.status, r.read().decode(), r.headers
    except urllib.error.HTTPError as e:
        status, text, headers = e.code, e.read().decode(), e.headers
    except OSError as e:
        return 0, {'error': str(e)}, {}
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    return status, parsed, headers


def die(msg):
    sys.stderr.write(msg + '\n')
    sys.exit(1)


def token_for(user, password, project):
    body = {'auth': {'identity': {'methods': ['password'], 'password': {'user': {
        'name': user, 'domain': {'name': 'Default'}, 'password': password}}},
        'scope': {'project': {'name': project, 'domain': {'name': 'Default'}}}}}
    status, parsed, headers = call('POST', '/auth/tokens', body)
    if status != 201:
        return None, status, parsed
    return headers['X-Subject-Token'], status, parsed


def first(token, path, key):
    status, parsed, _ = call('GET', path, token=token)
    if status != 200:
        die('GET %s failed: HTTP %s %s' % (path, status, parsed))
    items = parsed.get(key, [])
    return items[0] if items else None


def check():
    for project, user, _ in ACCOUNTS:
        token, _, _ = token_for(user, USER_PW, project)
        if not token:
            sys.exit(1)
    sys.exit(0)


def ensure():
    token, status, parsed = token_for('admin', ADMIN_PW, 'admin')
    if token is None:
        die('admin token failed: HTTP %s %s' % (status, parsed))
    for project, user, role in ACCOUNTS:
        ensure_account(token, project, user, role)


def ensure_account(token, PROJECT, USER, ROLE):
    project = first(token, '/projects?name=' + PROJECT + '&domain_id=default', 'projects')
    if project is None:
        s, p, _ = call('POST', '/projects', {'project': {'name': PROJECT, 'domain_id': 'default',
            'description': 'Tempest runs as a user of this project (made by Orphera)'}}, token)
        if s != 201:
            die('creating project %s failed: HTTP %s %s' % (PROJECT, s, p))
        project = p['project']
        print('made project %s' % PROJECT)
    user = first(token, '/users?name=' + USER + '&domain_id=default', 'users')
    if user is None:
        s, p, _ = call('POST', '/users', {'user': {'name': USER, 'domain_id': 'default',
            'password': USER_PW, 'default_project_id': project['id']}}, token)
        if s != 201:
            die('creating user %s failed: HTTP %s %s' % (USER, s, p))
        user = p['user']
        print('made user %s' % USER)
    else:
        s, p, _ = call('PATCH', '/users/' + user['id'], {'user': {'password': USER_PW,
            'default_project_id': project['id']}}, token)
        if s != 200:
            die('setting the password of %s failed: HTTP %s %s' % (USER, s, p))
    role = first(token, '/roles?name=' + ROLE, 'roles')
    if role is None:
        die('role %s not found in Keystone' % ROLE)
    s, p, _ = call('PUT', '/projects/%s/users/%s/roles/%s' % (project['id'], user['id'], role['id']), None, token)
    if s not in (200, 204):
        die('granting %s to %s failed: HTTP %s %s' % (ROLE, USER, s, p))
    print('%s has role %s in project %s' % (USER, ROLE, PROJECT))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'check':
        check()
    elif cmd == 'ensure':
        ensure()
    else:
        die('usage: orphera-tempest-account check | ensure')
"""

  private def helper: String =
    helperPython
      .replace("@@KS@@", pyString(ProdSite.keystoneUrl + "/v3"))
      .replace("@@CA@@", pyString(caPath))
      .replace("@@ADMINPW@@", pyString(adminPassword.reveal))
      .replace(
        "@@ACCOUNTS@@",
        accounts
          .map((p, u, r) => s"(${pyString(p)}, ${pyString(u)}, ${pyString(r)})")
          .mkString("[", ", ", "]")
      )
      .replace("@@USERPW@@", pyString(tempestPassword.reveal))

  def describe(target: Node): List[ApplyResource] =
    val configDir =
      directory(dir, mode = "0750", owner = "root", group = "root")
    val ca = file(caPath, caText, mode = "0644", owner = "root", group = "root")
      .after(configDir)
    val helperFile = secretFile(
      helperPath,
      Secret(helper), // it holds the admin and the tempest passwords
      mode = "0700",
      owner = "root",
      group = "root"
    ).after(ca)
    val account = command(
      s"the projects $projectList and their users exist on ${target.name}, and the users can sign in",
      s"$helperPath ensure",
      unless = present,
      timeout = 120
    ).after(helperFile)
    List(configDir, ca, helperFile, account)
