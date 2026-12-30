// SPDX-License-Identifier: Apache-2.0

import orphera.orchestrator.*

// Tempest on the prod cloud, as a declarative description (OrpheraApply): the Tempest 2025.1 tag (43.0.0) in a Python virtualenv
// on the first control node, what it needs in the cloud, and a command to run it. It builds on prod_tempest_account.scala (the
// project and user `tempest`); apply that first.
//
//   orphera apply manifests/prod_tempest_install.scala --check
//   orphera apply manifests/prod_tempest_install.scala
//   orphera run --nodes prod0 --timeout 1800 -- /usr/local/sbin/orphera-tempest smoke
//
// What it makes, on prod0 (the node must reach pypi.org, releases.openstack.org and download.cirros-cloud.net):
//   - /opt/orphera-tempest/venv with tempest 43.0.0 and python-openstackclient, pinned by the 2025.1 upper constraints
//   - /usr/local/sbin/orphera-tempest-fixtures, which as admin sets quotas for the project tempest, makes two flavors
//     (tempest.nano, tempest.micro), two public copies of the cirros 0.6.3 image, the network tempest-net with a router to
//     the external network `provider`, and writes /var/lib/orphera-tempest/workspace/etc/tempest.conf and accounts.yaml from
//     their ids. It is the only thing here that uses admin, apart from `orphera-tempest designate`; Tempest itself runs as the user tempest.
//     `orphera-tempest designate` uses a second directory, workspace/etc-admin, with the same tempest.conf and an accounts.yaml
//     that has more accounts: the admin account (the plugin's tests ask for one, and are skipped without), and three more
//     users (a member and a reader only in the project tempest, a member in the project tempest-demo) for its project member,
//     project reader and one more member
//     (made by prod_tempest_account.scala); no other run sees them.
//     `orphera-tempest octavia` uses a third directory, workspace/etc-octavia, whose accounts.yaml has the accounts the
//     Octavia plugin's classes ask for: `tempest` as the primary user, five users of projects of their own (two members,
//     two readers, an administrator) and the admin account (made by prod_tempest_account.scala).
//   - /usr/local/sbin/orphera-tempest: runs the venv's `tempest` in the workspace; `smoke` is `tempest run --smoke
//     --concurrency 1` without the plugins' own smoke tests (they ask for accounts the normal directory does not have), `full` the API tests of Nova, Glance, Neutron and Cinder one at a time, `last` and `failing` show the
//     previous run; `designate` the API tests of the Designate plugin (designate_tempest_plugin.tests.api); `octavia [part
//     of a test name]` the API tests of the Octavia plugin (octavia_tempest_plugin.tests.api), all of them or those whose
//     name contains the text; anything else
//     goes to `tempest` as given (`orphera-tempest run --regex tempest.api.compute.servers`).
//   - the Designate plugin (designate-tempest-plugin 0.25.0, the 2025.1 release) in the same virtualenv, with its
//     [dns] section in tempest.conf: the three BIND9 servers (the control nodes, port 53) it asks to see a change go live
//   - the Octavia plugin (octavia-tempest-plugin 3.0.0, the 2025.1 release) in the same virtualenv, with
//     `load_balancer = true` and a [load_balancer] section in tempest.conf (no IPv6 tests: the cloud has none)
//   - the Trove plugin (trove-tempest-plugin 2.5.0, the 2025.1 release) in the same virtualenv, with `trove = true` and a
//     [database] section in tempest.conf: the datastore mysql at the version of prod_trove_datastore.scala (TROVE_MYSQL_VERSION,
//     default 8.0.29), the flavor orphera-trove for the guests (made by prod_trove_guest_image.scala), a second flavor
//     orphera-trove-resize (2 vCPUs, 3 GB; made here) for the resize test, and the network tempest-net of the project tempest,
//     which has a router to the provider network, for the instances' own port (Trove gives each a floating IP from it).
//     `orphera-tempest trove [part of a test name]` runs the plugin's MySQL scenario classes (basic, actions, update access)
//     with workspace/etc-admin (the plugin's classes ask for the admin account too). The backup, Cinder backup and replication
//     classes are not run: prod Trove has neither backups to Swift nor replication yet (prod_trove_cluster.scala).
//
//   - the Magnum plugin (magnum-tempest-plugin 2.7.0, the 2025.1 release) and python-magnumclient (for `openstack coe ...`) in the
//     same virtualenv, with `magnum = true` and a [magnum] section in tempest.conf made from the cluster template orphera-k8s
//     that prod_magnum_cluster.scala makes (its image, flavors, DNS server, network driver and external network), so that the
//     plugin's clusters are the ones that work on this cloud. `orphera-tempest magnum [part of a test name]` runs the plugin's
//     API tests with the accounts of etc-admin: the cluster test builds a real Kubernetes cluster in the project tempest (15 to
//     40 minutes); the RBAC classes skip themselves (Magnum does not enforce scope here).
//
// A second run changes nothing. The script holds no password; they are in /etc/orphera-tempest/env (0600, root): the
// admin password (secret prod/keystone/admin) and the tempest user's (prod/tempest/password).
//
// Not done here: validation over SSH (run_validation is false: it needs floating addresses reachable from prod0), the
// Trove backup and replication tests, the Octavia scenario tests (they need validation over SSH and a test web server on the
// member servers), a way to run it on a schedule. How to use it: docs/PROD-TEMPEST.md. Not compiled or run where this was written;
// the fixtures script was run against a stand-in for the openstack client only.
object prod_tempest_install extends OrpheraApply:
  /** The prod cloud's names, addresses and ports: config/prod-site.env. */
  private object ProdSite:
    private val site = SiteFile.load("prod-site.env", "PROD_SITE")
    def vip: String = site.str("PROD_VIP")
    def keystonePort: Int = site.int("PROD_PORT_KEYSTONE", 1, 65535)
    def controlNodes: List[(String, String)] = site.nodes("PROD_CONTROL_NODES")
    def keystoneUrl: String = s"https://$vip:$keystonePort"
    def dnsPort: Int = site.int("PROD_PORT_DNS", 1, 65535)

    /** The BIND9 servers of Designate's pool, one per control node:
      * `address:port`, as the plugin's `nameservers` wants.
      */
    def dnsNameservers: List[String] =
      controlNodes.map((_, address) => s"$address:$dnsPort")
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

  private val etcDir = "/etc/orphera-tempest"
  private val caPath = s"$etcDir/ca.crt"
  private val envPath = s"$etcDir/env"
  private val base = "/opt/orphera-tempest"
  private val venv = s"$base/venv"
  private val constraints = s"$base/upper-constraints.txt"
  private val state = "/var/lib/orphera-tempest"
  private val workspace = s"$state/workspace"
  private val tempestVersion = "43.0.0" // the tag for OpenStack 2025.1
  private val designatePluginVersion = "0.25.0" // the release of 2025.1 (Epoxy)
  private val octaviaPluginVersion =
    "3.0.0" // the release of 2025.1 (Epoxy), 2025-03-25
  private val trovePluginVersion =
    "2.5.0" // the release of 2025.1 (Epoxy), 2025-03-21
  // The MySQL version of the datastore (prod_trove_datastore.scala reads the same variable): the plugin makes its instances
  // from the default version it is told, which has to be one the datastore has.
  private val troveMysqlVersion = sys.env
    .get("TROVE_MYSQL_VERSION")
    .map(_.trim)
    .filter(_.nonEmpty)
    .getOrElse("8.0.29")
  private val magnumPluginVersion =
    "2.7.0" // the release of 2025.1 (Epoxy), 2025-03-21
  // The cluster template prod_magnum_cluster.scala makes; the plugin's [magnum] settings are read from it.
  private val magnumTemplate = "orphera-k8s"
  private val fixturesPath = "/usr/local/sbin/orphera-tempest-fixtures"
  private val wrapperPath = "/usr/local/sbin/orphera-tempest"

  // The file the fixtures script reads its credentials from: name=value lines, read by the script itself, never by a shell.
  private def envText: String =
    List(
      s"OS_AUTH_URL=${ProdSite.keystoneUrl}/v3",
      "OS_USERNAME=admin",
      s"OS_PASSWORD=${adminPassword.reveal}",
      "OS_PROJECT_NAME=admin",
      "OS_USER_DOMAIN_NAME=Default",
      "OS_PROJECT_DOMAIN_NAME=Default",
      "OS_IDENTITY_API_VERSION=3",
      s"OS_CACERT=$caPath",
      s"TEMPEST_PASSWORD=${tempestPassword.reveal}",
      s"TEMPEST_DNS_NAMESERVERS=${ProdSite.dnsNameservers.mkString(",")}",
      s"TEMPEST_TROVE_MYSQL_VERSION=$troveMysqlVersion",
      s"TEMPEST_MAGNUM_TEMPLATE=$magnumTemplate",
      ""
    ).mkString("\n")

  private val fixturesPython: String =
    """#!/usr/bin/python3
# Makes and checks what Tempest needs on the prod cloud (written by Orphera): quotas for the project,
# two flavors, two copies of the cirros image, a network with a router to the provider network, and the
# Tempest configuration made from their ids.
#   check   exit 0 when everything is there and the configuration matches, else 1, quietly
#   ensure  make what is missing (as admin), then write the configuration
import json, os, subprocess, sys, urllib.request

BASE = '/opt/orphera-tempest'
STATE = '/var/lib/orphera-tempest'
CONF_DIR = STATE + '/workspace/etc'
ADMIN_DIR = STATE + '/workspace/etc-admin'  # the same configuration with an admin account, for the plugins that need one
OCTAVIA_DIR = STATE + '/workspace/etc-octavia'  # and the accounts of the Octavia plugin's classes (see OCTAVIA_USERS)
ENV_FILE = '/etc/orphera-tempest/env'
OPENSTACK = BASE + '/venv/bin/openstack'
# Two projects: the one Tempest normally uses, and a second account for the test classes that ask for a second set of
# credentials (a project reader next to the primary user). Each has its own quotas, network, subnet and router.
PROJECTS = ['tempest', 'tempest-alt']
# The users that the Designate plugin's classes ask for besides the two above: (user, project, role), a project member and
# a project reader in the project tempest (next to the primary user) and one more member in a project of its own (the
# tests share the primary's zone with its project, which cannot be the primary's); made by prod_tempest_account.scala,
# used only in ADMIN_DIR.
EXTRA_USERS = [('tempest-member', 'tempest', 'member'), ('tempest-demo', 'tempest-demo', 'member'),
               ('tempest-reader', 'tempest', 'reader')]
DEMO_PROJECT = 'tempest-demo'
# What the Octavia plugin's classes ask for: admin, primary, and one account each for an administrator, two readers (an
# observer and a global observer) and two members, which must be in different projects (the tests check that one member
# cannot see another's load balancers). Each is a user of a project of its own, named like it, made by
# prod_tempest_account.scala; (user, role). Two administrators are needed: `admin` takes one and the plugin's own
# administrator another, and Tempest hands out one account per request. Used only in OCTAVIA_DIR, where `tempest` has the
# role member only (no reader) and `tempest-alt` is left out, so each request has the same kind of accounts to choose from.
OCTAVIA_USERS = [('tempest-lb-member', 'member'), ('tempest-lb-member2', 'member'), ('tempest-lb-observer', 'reader'),
                 ('tempest-lb-global-observer', 'reader'), ('tempest-lb-admin', 'admin')]
DIRS = [(CONF_DIR, ''), (ADMIN_DIR, 'etc-admin/'), (OCTAVIA_DIR, 'etc-octavia/')]  # (directory, name in messages)
# Tempest picks an account for a role from the matching ones in an order that changes with every run (a set of hashes,
# and Python's string hashes differ per process). A request for a project member (role member, project scope) and the
# request for the credential `demo` (role member alone) both match every account that has the role member in a project,
# so which user got which was luck: the transfer tests need the project member in the project of the primary user, and
# the shared-zone tests need `demo` in another one. An account given by project id, not by name, has no project scope for
# Tempest, so it matches only the request that asks for the role alone: tempest-alt and tempest-demo are named by id in
# ETC_ADMIN, and the project member is then always tempest-member, and `demo` always tempest-demo.
# What the Trove plugin's classes use: the flavor Trove boots its guests with (orphera-trove, made by prod_trove_guest_image.scala:
# it is only named in tempest.conf) and a larger one for the resize test, made here: (id, name, vcpus, RAM in MB, disk in GB).
# The disk is the same, so the guest's volume and root disk are not asked to grow.
TROVE_FLAVOR = 'orphera-trove'
TROVE_RESIZE = ('orphera-trove-resize', 'tempest.trove-resize', 2, 3072, 10)
EXTERNAL = 'provider'
NET, SUBNET, ROUTER = 'tempest-net', 'tempest-subnet', 'tempest-router'
CIDR = '10.99.0.0/24'
CIRROS = '0.6.3'
CIRROS_URL = 'https://download.cirros-cloud.net/%s/cirros-%s-x86_64-disk.img' % (CIRROS, CIRROS)
IMAGES = ['cirros-%s-tempest' % CIRROS, 'cirros-%s-tempest-alt' % CIRROS]
FLAVORS = [('tempest.nano', 256, 1), ('tempest.micro', 384, 2)]
# What the project may use: Tempest runs one test at a time here, so this is far more than it needs.
QUOTAS = {'instances': 10, 'cores': 10, 'ram': 16384, 'volumes': 10, 'gigabytes': 100, 'snapshots': 10,
          'backups': 10, 'floating_ips': 10, 'networks': 20, 'subnets': 20, 'ports': 100, 'routers': 5,
          'security_groups': 50, 'security_group_rules': 500}
QUOTA_FLAGS = {'floating_ips': '--floating-ips', 'security_groups': '--secgroups',
               'security_group_rules': '--secgroup-rules'}


def load_env():
    env = {}
    with open(ENV_FILE) as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith('#') and '=' in line:
                k, v = line.split('=', 1)
                env[k] = v
    return env


ENV = load_env()
# What the Magnum plugin's classes use: the cluster template that prod_magnum_cluster.scala makes (named in the env file;
# the plugin's image, flavors, DNS server, network driver and external network are read from it).
MAGNUM_TEMPLATE = ENV.get('TEMPEST_MAGNUM_TEMPLATE')


def osc(*args, check=True):
    # Runs the openstack client as admin; returns the parsed JSON when -f json is the last option.
    env = dict(os.environ)
    env.update({k: v for k, v in ENV.items() if k.startswith('OS_')})
    p = subprocess.run([OPENSTACK] + list(args), env=env, capture_output=True, text=True)
    if p.returncode != 0:
        if check:
            sys.stderr.write('openstack %s failed: %s\n' % (' '.join(args), p.stderr.strip()))
            sys.exit(1)
        return None
    if args[-2:] == ('-f', 'json'):
        return json.loads(p.stdout or 'null')
    return p.stdout


def first(items, name):
    for i in items or []:
        if i.get('Name', i.get('name')) == name:
            return i
    return None


def quotas(project):
    # The client names three of them differently from the table of the older client (secgroups, secgroup-rules).
    alias = {'secgroups': 'security_groups', 'secgroup_rules': 'security_group_rules'}
    rows = osc('quota', 'show', project, '-f', 'json')
    names = [(r['Resource'].replace('-', '_'), r['Limit']) for r in rows]
    return {alias.get(k, k): v for k, v in names}


def flavor(name):
    return osc('flavor', 'show', name, '-f', 'json', check=False)


def image(name):
    return osc('image', 'show', name, '-f', 'json', check=False)


def external_id():
    n = osc('network', 'show', EXTERNAL, '-f', 'json')
    return n['id']


def ident(o):
    return o.get('id', o.get('ID'))


def listed(kind, project, name):
    # The network, subnet or router of that name in that project, or None. Both projects have one of each name, so
    # everything after this goes by id.
    return first(osc(kind, 'list', '--project', project, '-f', 'json'), name)


def gather_project(project):
    r = {'id': osc('project', 'show', project, '-f', 'json')['id'], 'quotas': quotas(project),
         'net': listed('network', project, NET), 'subnet': listed('subnet', project, SUBNET), 'router': None}
    router = listed('router', project, ROUTER)
    if router:
        r['router'] = osc('router', 'show', ident(router), '-f', 'json')
    return r


def gather():
    # Everything as it is now; None where it is missing.
    exts = osc('extension', 'list', '--network', '-f', 'json') or []
    s = {'external': external_id(),
         'extensions': sorted(e.get('Alias', e.get('alias')) for e in exts if e.get('Alias', e.get('alias'))),
         'projects': {p: gather_project(p) for p in PROJECTS}}
    # the id of the project of tempest-demo, which etc-admin/accounts.yaml names by id (see render)
    s['demo_project_id'] = osc('project', 'show', DEMO_PROJECT, '-f', 'json')['id']
    s['flavors'] = {n: flavor(n) for n, _, _ in FLAVORS}
    s['trove_resize'] = flavor(TROVE_RESIZE[1])
    s['images'] = {n: image(n) for n in IMAGES}
    s['magnum'] = osc('coe', 'cluster', 'template', 'show', MAGNUM_TEMPLATE, '-f', 'json', check=False) if MAGNUM_TEMPLATE else None
    return s


def json_or_none(v):
    if isinstance(v, str):
        v = v.strip()
        if not v or v == 'null' or v == 'None':
            return None
        try:
            return json.loads(v)
        except ValueError:
            return v
    return v


def router_ports(router, sub_id):
    rows = osc('port', 'list', '--router', ident(router), '-f', 'json')
    return any(sub_id in json.dumps(r.get('Fixed IP Addresses')) for r in rows or [])


def router_gateway(r):
    return bool(json_or_none(r['router'].get('external_gateway_info')))


def missing(s):
    # What is not as wanted, by name; empty when everything is there.
    out = ['flavor ' + n for n, v in s['flavors'].items() if v is None]
    if s['trove_resize'] is None:
        out.append('flavor ' + TROVE_RESIZE[1])
    out += ['image ' + n for n, v in s['images'].items() if v is None]
    if MAGNUM_TEMPLATE and s['magnum'] is None:
        out.append('cluster template %s (made by prod_magnum_cluster.scala)' % MAGNUM_TEMPLATE)
    for p, r in s['projects'].items():
        out += ['%s: quota %s is %s' % (p, k, r['quotas'].get(k)) for k, v in QUOTAS.items() if r['quotas'].get(k) != v]
        if not r['net']:
            out.append('%s: network %s' % (p, NET))
        if not r['subnet']:
            out.append('%s: subnet %s' % (p, SUBNET))
        if not r['router']:
            out.append('%s: router %s' % (p, ROUTER))
        else:
            if not router_gateway(r):
                out.append('%s: the gateway of router %s' % (p, ROUTER))
            if r['subnet'] and not router_ports(r['router'], ident(r['subnet'])):
                out.append('%s: the interface of router %s on %s' % (p, ROUTER, SUBNET))
    return out


def render(s, conf_dir=CONF_DIR):
    f1, f2 = [ident(s['flavors'][n]) for n, _, _ in FLAVORS]
    i1, i2 = [ident(s['images'][n]) for n in IMAGES]
    lines = [
        '[DEFAULT]', 'use_stderr = false', 'log_file = tempest.log', 'log_dir = %s/workspace/logs' % STATE, '',
        '[auth]', 'use_dynamic_credentials = false', 'create_isolated_networks = false',
        'test_accounts_file = %s/accounts.yaml' % conf_dir, 'default_credentials_domain_name = Default', '',
        '[identity]', 'auth_version = v3', 'uri_v3 = %s' % ENV['OS_AUTH_URL'],
        'ca_certificates_file = /etc/orphera-tempest/ca.crt', '',
        '[service_available]', 'nova = true', 'neutron = true', 'glance = true', 'cinder = true',
        'swift = true', 'heat = false', 'horizon = false', 'designate = true', 'load_balancer = true', 'trove = true', 'magnum = true', '',
        # Object storage is the Ceph RADOS Gateway's Swift API (prod_rgw_cluster.scala). Container sync is a Swift feature
        # the gateway does not have.
        '[object-storage-feature-enabled]', 'container_sync = false', '',
        '[compute]', 'image_ref = %s' % i1, 'image_ref_alt = %s' % i2, 'flavor_ref = %s' % f1,
        'flavor_ref_alt = %s' % f2, 'fixed_network_name = %s' % NET, 'build_timeout = 300', '',
        '[network]', 'public_network_id = %s' % s['external'], 'floating_network_name = %s' % EXTERNAL, '',
        '[network-feature-enabled]', 'ipv6 = false', 'ipv6_subnet_attributes = false',
        'api_extensions = %s' % ','.join(s['extensions']), '',
        '[volume]', 'catalog_type = volumev3', 'build_timeout = 300', 'storage_protocol = ceph', '',
        '[validation]', 'run_validation = false', '',
        # Octavia plugin: the cloud has no IPv6, so the tests that make IPv6 subnets are left out; the provider, the
        # topology (SINGLE) and the roles of the plugin are the defaults, which are what the cloud has.
        '[load_balancer]', 'test_with_ipv6 = false', '']
    if ENV.get('TEMPEST_DNS_NAMESERVERS'):
        # Designate plugin: the servers it asks for the zones and records it made (without them its tests that look
        # at the name servers are skipped).
        lines += ['[dns]', 'nameservers = %s' % ENV['TEMPEST_DNS_NAMESERVERS'], '']
    if ENV.get('TEMPEST_TROVE_MYSQL_VERSION'):
        # Trove plugin: the one datastore prod has, its default version, the flavors of the guest and of the resize test,
        # and the project's own network (it has a router to the provider network: Trove gives an instance with public
        # access a floating IP from there). The Cinder type for the instances' volumes is the one every Cinder has;
        # no Swift account is removed after a test (the classes that use Swift are not run).
        lines += ['[database]', 'enabled_datastores = mysql',
                  'default_datastore_versions = mysql:%s' % ENV['TEMPEST_TROVE_MYSQL_VERSION'],
                  'flavor_id = %s' % TROVE_FLAVOR, 'resize_flavor_id = %s' % TROVE_RESIZE[0],
                  'volume_type = __DEFAULT__', 'shared_network = %s' % NET, 'remove_swift_account = false', '']
    if s.get('magnum'):
        # Magnum plugin: the settings of the cluster template that works on this cloud. The plugin makes its own cluster
        # templates from them (the ClusterTemplate classes) and builds its clusters from the template itself
        # (cluster_template_id). No logs are copied from the nodes (that needs SSH to them); a cluster is waited for 45
        # minutes (the test itself is stopped after an hour).
        t = s['magnum']
        wanted = [('image_id', 'image_id'), ('nic_id', 'external_network_id'), ('flavor_id', 'flavor_id'),
                  ('master_flavor_id', 'master_flavor_id'), ('dns_nameserver', 'dns_nameserver'), ('coe', 'coe'),
                  ('network_driver', 'network_driver'), ('cluster_template_id', 'uuid')]
        lines += ['[magnum]'] + ['%s = %s' % (k, t[f]) for k, f in wanted if t.get(f)]
        lines += ['cluster_creation_timeout = 45', 'copy_logs = false', 'copy_logs_success = false', '']
    conf = '\n'.join(lines)
    password = ENV['TEMPEST_PASSWORD'].replace("'", "''")
    rows = []
    wide = conf_dir == ADMIN_DIR  # the runs of the plugins that ask for more accounts than the others
    octavia = conf_dir == OCTAVIA_DIR
    for p in PROJECTS[:1] if octavia else PROJECTS:  # the user is named like its project
        project = '  project_name: ' + p
        if wide and p != PROJECTS[0]:
            project = '  project_id: ' + s['projects'][p]['id']
        rows += ['- username: ' + p, project, "  password: '" + password + "'",
                 '  roles:', '  - member']
        if not wide and not octavia:
            rows += ['  - reader']  # here only tempest-reader has the role reader, so a project reader is never a member
    if wide:
        for user, project, role in EXTRA_USERS:
            by = '  project_id: ' + s['demo_project_id'] if project == DEMO_PROJECT else '  project_name: ' + project
            rows += ['- username: ' + user, by, "  password: '" + password + "'",
                     '  roles:', '  - ' + role]
    if octavia:
        for user, role in OCTAVIA_USERS:
            rows += ['- username: ' + user, '  project_name: ' + user, "  password: '" + password + "'",
                     '  roles:', '  - ' + role]
    if wide or octavia:  # the admin account: only for the runs that use these directories
        rows += ['- username: ' + ENV['OS_USERNAME'], '  project_name: ' + ENV['OS_PROJECT_NAME'],
                 "  password: '" + ENV['OS_PASSWORD'].replace("'", "''") + "'", '  roles:', '  - admin']
    accounts = '\n'.join(rows + [''])
    return conf, accounts


def read(path):
    try:
        with open(path) as f:
            return f.read()
    except OSError:
        return None


def write(path, text, mode):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    fd = os.open(path + '.new', os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    with os.fdopen(fd, 'w') as f:
        f.write(text)
    os.chmod(path + '.new', mode)
    os.replace(path + '.new', path)


def check():
    s = gather()
    if missing(s):
        sys.exit(1)
    ok = True
    for d, _ in DIRS:
        conf, accounts = render(s, d)
        ok = ok and read(d + '/tempest.conf') == conf and read(d + '/accounts.yaml') == accounts
    sys.exit(0 if ok else 1)


def download_cirros():
    path = '%s/cirros-%s-x86_64-disk.img' % (STATE, CIRROS)
    if os.path.exists(path):
        return path
    os.makedirs(STATE, exist_ok=True)
    sums = urllib.request.urlopen(CIRROS_URL.rsplit('/', 1)[0] + '/MD5SUMS', timeout=60).read().decode()
    want = [l.split()[0] for l in sums.splitlines() if l.strip().endswith(os.path.basename(path))]
    if not want:
        sys.stderr.write('no checksum for %s in MD5SUMS\n' % os.path.basename(path))
        sys.exit(1)
    tmp = path + '.part'
    with urllib.request.urlopen(CIRROS_URL, timeout=120) as r, open(tmp, 'wb') as f:
        f.write(r.read())
    import hashlib
    have = hashlib.md5(open(tmp, 'rb').read()).hexdigest()
    if have != want[0]:
        os.remove(tmp)
        sys.stderr.write('md5 of the cirros download is %s, not %s\n' % (have, want[0]))
        sys.exit(1)
    os.replace(tmp, path)
    return path


def ensure():
    s = gather()
    changed = []
    for name, ram, disk in FLAVORS:
        if s['flavors'][name] is None:
            osc('flavor', 'create', '--vcpus', '1', '--ram', str(ram), '--disk', str(disk), '--public', name, '-f', 'json')
            changed.append('flavor ' + name)
    if s['trove_resize'] is None:
        fid, fname, cpus, ram, disk = TROVE_RESIZE
        osc('flavor', 'create', '--id', fid, '--vcpus', str(cpus), '--ram', str(ram), '--disk', str(disk), '--public', fname, '-f', 'json')
        changed.append('flavor ' + fname)
    no_images = [n for n in IMAGES if s['images'][n] is None]
    if no_images:
        path = download_cirros()
        for n in no_images:
            osc('image', 'create', '--file', path, '--disk-format', 'qcow2', '--container-format', 'bare',
                '--public', n, '-f', 'json')
            changed.append('image ' + n)
    for p in PROJECTS:
        r = s['projects'][p]
        if any(r['quotas'].get(k) != v for k, v in QUOTAS.items()):
            args = ['quota', 'set']
            for k, v in QUOTAS.items():
                args += [QUOTA_FLAGS.get(k, '--' + k.replace('_', '-')), str(v)]
            osc(*(args + [p]))
            changed.append(p + ': quotas')
        if not r['net']:
            osc('network', 'create', '--project', p, NET, '-f', 'json')
            r['net'] = listed('network', p, NET)
            changed.append('%s: network %s' % (p, NET))
        if not r['subnet']:
            osc('subnet', 'create', '--project', p, '--network', ident(r['net']), '--subnet-range', CIDR, SUBNET, '-f', 'json')
            r['subnet'] = listed('subnet', p, SUBNET)
            changed.append('%s: subnet %s' % (p, SUBNET))
        if not r['router']:
            osc('router', 'create', '--project', p, ROUTER, '-f', 'json')
            r['router'] = osc('router', 'show', ident(listed('router', p, ROUTER)), '-f', 'json')
            changed.append('%s: router %s' % (p, ROUTER))
        if not router_gateway(r):
            osc('router', 'set', '--external-gateway', EXTERNAL, ident(r['router']))
            changed.append(p + ': router gateway')
        if not router_ports(r['router'], ident(r['subnet'])):
            osc('router', 'add', 'subnet', ident(r['router']), ident(r['subnet']))
            changed.append(p + ': router interface')
    s = gather()
    left = missing(s)
    if left:
        sys.stderr.write('still missing after making it: %s\n' % '; '.join(left))
        sys.exit(1)
    for d, tag in DIRS:
        conf, accounts = render(s, d)
        if read(d + '/tempest.conf') != conf:
            write(d + '/tempest.conf', conf, 0o600)
            changed.append(tag + 'tempest.conf')
        if read(d + '/accounts.yaml') != accounts:
            write(d + '/accounts.yaml', accounts, 0o600)
            changed.append(tag + 'accounts.yaml')
    print('made: %s' % (', '.join(changed) if changed else 'nothing'))


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'check':
        check()
    elif cmd == 'ensure':
        ensure()
    else:
        sys.stderr.write('usage: orphera-tempest-fixtures check | ensure\n')
        sys.exit(1)
"""

  private val wrapperText: String =
    s"""#!/bin/sh
       |# Runs Tempest on the prod cloud (written by Orphera): orphera-tempest smoke | <any tempest arguments>
       |cd $workspace || exit 1
       |export TEMPEST_CONFIG_DIR=$workspace/etc
       |# stestr needs a .stestr.conf here that points at the tests of the installed package (what `tempest init` writes).
       |if [ ! -f .stestr.conf ]; then
       |  top=$$($venv/bin/python -c 'import os, tempest; print(os.path.dirname(os.path.dirname(tempest.__file__)))') || exit 1
       |  printf '[DEFAULT]\\ntest_path=%s/tempest/test_discover\\ntop_dir=%s\\n' "$$top" "$$top" > .stestr.conf
       |fi
       |case "$$1" in
       |  smoke) shift; set -- run --smoke --exclude-regex '^(designate|octavia|trove|magnum)_tempest_plugin\\.' --concurrency 1 "$$@" ;;
       |  full) shift; set -- run --concurrency 1 --regex '^tempest\\.api\\.(compute|image|network|volume)\\.' "$$@" ;;
       |  designate) shift; export TEMPEST_CONFIG_DIR=$workspace/etc-admin
       |    set -- run --concurrency 1 --regex '^designate_tempest_plugin\\.tests\\.api\\.' "$$@" ;;
       |  octavia) shift; export TEMPEST_CONFIG_DIR=$workspace/etc-octavia
       |    re='^octavia_tempest_plugin\\.tests\\.api\\.'
       |    case "$$1" in ''|-*) ;; *) re="$$re.*$$1"; shift ;; esac
       |    set -- run --concurrency 1 --regex "$$re" "$$@" ;;
       |  trove) shift; export TEMPEST_CONFIG_DIR=$workspace/etc-admin
       |    re='^trove_tempest_plugin\\.tests\\.scenario\\.'
       |    case "$$1" in ''|-*) ;; *) re="$$re.*$$1"; shift ;; esac
       |    set -- run --concurrency 1 --regex "$$re" --exclude-regex '\\.(test_backup|test_cinder_backup|test_replication)\\.' "$$@" ;;
       |  swift) shift
       |    # Seven tests are left out because the Ceph gateway answers differently from Swift (docs/PROD-TEMPEST.md, *The object
       |    # storage tests*): account metadata headers, listing an account with another project's token, the metadata limits
       |    # (not in its capabilities), versioning with X-Versions-Location, and container sync (a 10 minute wait).
       |    re='^tempest\\.api\\.object_storage\\.'
       |    case "$$1" in ''|-*) ;; *) re="$$re.*$$1"; shift ;; esac
       |    set -- run --concurrency 1 --regex "$$re" --exclude-regex '\\.(test_list_no_account_metadata|test_list_containers_with_non_authorized_user|test_create_container_metadata_(exceeds_overall_metadata_count|name_exceeds_max_length|value_exceeds_max_length)|test_versioned_container)(\\[|$$)|\\.test_container_sync_middleware\\.' "$$@" ;;
       |  magnum) shift; export TEMPEST_CONFIG_DIR=$workspace/etc-admin
       |    # The cluster test writes what it finds in the cluster to /tmp/magnum-nodes (plugin 2.7.0 does not make it) and
       |    # runs /opt/stack/bin/kubectl on it; test_create_cluster_with_zero_nodes asks Magnum for a cluster of no nodes
       |    # without a microversion that allows it, which Magnum 2025.1 refuses (400), so it can only fail.
       |    # The plugin's ClusterTest deletes the key pair magnum-test of the tempest user when it finds it and makes it when it
       |    # does not, and leaves it behind: every second run would find no key pair for its cluster (404). It is deleted first.
       |    ( set -a; . /etc/orphera-tempest/env; set +a
       |      OS_USERNAME=tempest OS_PASSWORD="$$TEMPEST_PASSWORD" OS_PROJECT_NAME=tempest $venv/bin/openstack keypair delete magnum-test >/dev/null 2>&1 ) || true
       |    mkdir -p /tmp/magnum-nodes
       |    re='^magnum_tempest_plugin\\.tests\\.api\\.'
       |    case "$$1" in ''|-*) ;; *) re="$$re.*$$1"; shift ;; esac
       |    set -- run --concurrency 1 --regex "$$re" --exclude-regex '\\.test_create_cluster_with_zero_nodes(\\[|$$)' "$$@" ;;
       |  last) exec $venv/bin/stestr last ;;
       |  failing) exec $venv/bin/stestr failing --list ;;
       |esac
       |exec $venv/bin/tempest "$$@"
       |""".stripMargin

  def describe(target: Node): List[ApplyResource] =
    val python = pkg("python3-venv", updateCache = true)
    val etc = directory(etcDir, mode = "0750", owner = "root", group = "root")
    val ca = file(caPath, caText, mode = "0644", owner = "root", group = "root")
      .after(etc)
    val env = secretFile(
      envPath,
      Secret(envText),
      mode = "0600",
      owner = "root",
      group = "root"
    ).after(etc)
    val baseDir = directory(base, mode = "0755", owner = "root", group = "root")
    val stateDir =
      directory(state, mode = "0750", owner = "root", group = "root")
    val workDir =
      directory(workspace, mode = "0750", owner = "root", group = "root").after(
        stateDir
      )
    val confDir = directory(
      s"$workspace/etc",
      mode = "0750",
      owner = "root",
      group = "root"
    ).after(workDir)
    val logDir = directory(
      s"$workspace/logs",
      mode = "0750",
      owner = "root",
      group = "root"
    ).after(workDir)

    val venvMade = command(
      s"the Python virtualenv $venv exists on ${target.name}",
      s"python3 -m venv $venv",
      creates = s"$venv/bin/python",
      timeout = 300
    ).after(python, baseDir)
    val constraintsFile = command(
      s"the 2025.1 upper constraints are in $constraints",
      s"""set -e
         |curl -fsSL -o $constraints.part https://releases.openstack.org/constraints/upper/2025.1
         |mv $constraints.part $constraints""".stripMargin,
      creates = constraints,
      timeout = 120
    ).after(baseDir)
    val installed = command(
      s"tempest $tempestVersion and the OpenStack client are installed in $venv",
      s"$venv/bin/pip install --disable-pip-version-check -c $constraints tempest==$tempestVersion python-openstackclient",
      unless =
        s"$venv/bin/pip show tempest 2>/dev/null | grep -q '^Version: $tempestVersion$$' && $venv/bin/pip show python-openstackclient >/dev/null 2>&1",
      timeout = 900
    ).after(venvMade, constraintsFile)

    val designatePlugin = command(
      s"the Designate tempest plugin $designatePluginVersion is installed in $venv",
      s"$venv/bin/pip install --disable-pip-version-check -c $constraints designate-tempest-plugin==$designatePluginVersion",
      unless =
        s"$venv/bin/pip show designate-tempest-plugin 2>/dev/null | grep -q '^Version: $designatePluginVersion$$'",
      timeout = 600
    ).after(installed)

    val octaviaPlugin = command(
      s"the Octavia tempest plugin $octaviaPluginVersion is installed in $venv",
      s"$venv/bin/pip install --disable-pip-version-check -c $constraints octavia-tempest-plugin==$octaviaPluginVersion",
      unless =
        s"$venv/bin/pip show octavia-tempest-plugin 2>/dev/null | grep -q '^Version: $octaviaPluginVersion$$'",
      timeout = 600
    ).after(designatePlugin)

    val trovePlugin = command(
      s"the Trove tempest plugin $trovePluginVersion is installed in $venv",
      s"$venv/bin/pip install --disable-pip-version-check -c $constraints trove-tempest-plugin==$trovePluginVersion",
      unless =
        s"$venv/bin/pip show trove-tempest-plugin 2>/dev/null | grep -q '^Version: $trovePluginVersion$$'",
      timeout = 600
    ).after(octaviaPlugin)

    // The plugin needs the `kubernetes` package (pulled in by its requirements); python-magnumclient gives the fixtures
    // `openstack coe cluster template show`.
    val magnumPlugin = command(
      s"the Magnum tempest plugin $magnumPluginVersion and python-magnumclient are installed in $venv",
      s"$venv/bin/pip install --disable-pip-version-check -c $constraints magnum-tempest-plugin==$magnumPluginVersion python-magnumclient",
      unless =
        s"$venv/bin/pip show magnum-tempest-plugin 2>/dev/null | grep -q '^Version: $magnumPluginVersion$$' && $venv/bin/pip show python-magnumclient >/dev/null 2>&1",
      timeout = 600
    ).after(trovePlugin)

    // The plugin's cluster test runs /opt/stack/bin/kubectl (a path of the plugin's own gate) on the cluster it made.
    val kubectl = command(
      s"kubectl is in $base/bin and linked from /opt/stack/bin/kubectl",
      s"""set -e
         |ver=$$(curl -fsSL https://dl.k8s.io/release/stable.txt)
         |mkdir -p $base/bin /opt/stack/bin
         |curl -fsSL -o $base/bin/kubectl.part https://dl.k8s.io/release/$$ver/bin/linux/amd64/kubectl
         |chmod 755 $base/bin/kubectl.part
         |mv $base/bin/kubectl.part $base/bin/kubectl
         |ln -sf $base/bin/kubectl /opt/stack/bin/kubectl""".stripMargin,
      unless =
        s"test -x $base/bin/kubectl && test -L /opt/stack/bin/kubectl && $base/bin/kubectl version --client >/dev/null 2>&1",
      timeout = 300
    ).after(baseDir)

    val fixturesFile = file(
      fixturesPath,
      fixturesPython,
      mode = "0700",
      owner = "root",
      group = "root"
    )
    val wrapper = file(
      wrapperPath,
      wrapperText,
      mode = "0755",
      owner = "root",
      group = "root"
    )
    val fixtures = command(
      s"the quotas, flavors, images, network and configuration Tempest needs exist on ${target.name}",
      s"$fixturesPath ensure",
      unless = s"$fixturesPath check >/dev/null 2>&1",
      timeout = 900
    ).after(
      installed,
      designatePlugin,
      octaviaPlugin,
      trovePlugin,
      magnumPlugin,
      fixturesFile,
      env,
      ca,
      confDir,
      logDir
    )

    List(
      python,
      etc,
      ca,
      env,
      baseDir,
      stateDir,
      workDir,
      confDir,
      logDir,
      venvMade,
      constraintsFile,
      installed,
      designatePlugin,
      octaviaPlugin,
      trovePlugin,
      magnumPlugin,
      kubectl,
      fixturesFile,
      wrapper,
      fixtures
    )
