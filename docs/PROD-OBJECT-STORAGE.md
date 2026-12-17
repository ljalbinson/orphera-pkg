# Object storage in the prod cloud (S3 and Swift)

The prod cloud has an object store: the Ceph RADOS Gateway (RGW) of the lab Ceph cluster, with its S3 API and its
Swift API, both signed in through the prod Keystone. This page says what it is made of, how to use it from the
command line, and what to look at when it does not work. How it is built is in the header of
`manifests/prod_rgw_cluster.scala`; [PROD-CLOUD.md](PROD-CLOUD.md) covers the rest of the cloud.

Status: built and tested on the real nodes on 2026-12-17 (`utils/prod-build.sh --only rgw`, 12 checks; a second
run changed nothing; the S3 commands below used by hand, Swift through the build's round trip; the lab RGW on tst0
still passes `manifests/test_rgw.sh`). The `openstack container`/`object` commands in the Swift section have not
been run by hand yet.

## What it is

| | |
|---|---|
| Endpoint | `https://prod.ljalbinson.com:8080` (the VIP 10.10.1.10, port `PROD_PORT_RGW`) |
| APIs | S3, and Swift at `/swift/v1` |
| Sign-in | the prod Keystone: EC2 credentials for S3, a Keystone token for Swift |
| Certificate | signed by the prod CA (`prod/keystone/ca-crt`), the same CA as Keystone's |
| Region (S3) | `us-east-1`, path-style addressing |
| Daemons | the cephadm service `rgw.prod`: one on each of tst0, tst1, tst2 (label `rgw-prod`), HTTPS on 7443 |
| Data | realm, zonegroup and zone `prod`; pools `prod.rgw.*` on the lab Ceph cluster |

haproxy on the prod control nodes passes the VIP's port 8080 through to the three daemons (`listen rgw_api`,
TCP, TLS untouched), so the certificate a client sees is RGW's own. Every setting is in `config/prod-site.env`
(`PROD_PORT_RGW`, `PROD_RGW_NODES`, `PROD_RGW_BACKEND_PORT`, `PROD_RGW_LABEL`, `PROD_RGW_REALM`).

The lab RGW on tst0 (service `rgw.orphera`, plain HTTP on 8080, the lab Keystone on tst6) is a separate object
store: no realm, its data in the pools `default.rgw.*`. Nothing written through one is visible through the other.

Each Keystone project gets its own namespace (`rgw_keystone_implicit_tenants`): a bucket made by a user of project
P is listed on the Ceph side as `<P's id>/<bucket>`, and another project can use the same bucket name.

## Setting up a shell (once per shell)

On scala0, in `orphera-pkg`. The OpenStack client: `utils/prod-openrc.sh` once (see PROD-CLOUD.md), then:

```
source ~/.config/openstack/prod-openrc.sh
```

The AWS command-line client: Ubuntu 24.04 has no `awscli` package any more, so it lives in a virtualenv of its
own (once per machine):

```
python3 -m venv ~/awscli-venv            # needs python3-venv
~/awscli-venv/bin/pip install awscli
sudo ln -s ~/awscli-venv/bin/aws /usr/local/bin/aws
```

(`sudo snap install aws-cli --classic` does the same.) Path-style addressing, once per user:

```
aws configure set default.s3.addressing_style path
```

S3 credentials: EC2 credentials in the prod Keystone for the user and project you are signed in as. This makes a
pair and puts it in the shell without copying it by hand:

```
read AK SK < <(openstack ec2 credentials create -f value -c access -c secret | tr '\n' ' ')
export AWS_ACCESS_KEY_ID=$AK AWS_SECRET_ACCESS_KEY=$SK AWS_DEFAULT_REGION=us-east-1
export AWS_CA_BUNDLE=~/.config/openstack/prod-keystone-ca.crt
E=https://prod.ljalbinson.com:8080
```

`AWS_CA_BUNDLE` is the prod CA that `prod-openrc.sh` wrote; it is also what signed the RGW certificate. Without
it every call fails with a certificate error. `openstack ec2 credentials list` shows the pairs you have; delete
the ones you no longer use (see "Cleaning up").

If scala0 cannot resolve `prod.ljalbinson.com`, add `10.10.1.10 prod.ljalbinson.com` to `/etc/hosts` (with sudo):
the certificate is for the name, so use the name, not the address.

## S3

```
aws --endpoint-url $E s3api list-buckets
aws --endpoint-url $E s3 mb s3://orphera-test
echo "hello from prod" > /tmp/hello.txt
aws --endpoint-url $E s3 cp /tmp/hello.txt s3://orphera-test/hello.txt
aws --endpoint-url $E s3 ls s3://orphera-test
aws --endpoint-url $E s3 cp s3://orphera-test/hello.txt /tmp/hello.back
aws --endpoint-url $E s3api head-object --bucket orphera-test --key hello.txt
```

Large objects: the client switches to multipart uploads above 8 MB, and the haproxy listener allows 30 minutes
of client and server inactivity, so large transfers go through. Tested with 512 MB:

```
dd if=/dev/urandom of=/tmp/big.bin bs=1M count=512
aws --endpoint-url $E s3 cp /tmp/big.bin s3://orphera-test/big.bin
aws --endpoint-url $E s3 cp s3://orphera-test/big.bin /tmp/big.back
cmp /tmp/big.bin /tmp/big.back && echo same
```

A multipart upload also makes the pool `prod.rgw.buckets.non-ec` the first time.

Presigned URLs: a link anyone can fetch without credentials until it expires (seconds):

```
U=$(aws --endpoint-url $E s3 presign s3://orphera-test/hello.txt --expires-in 300)
curl --cacert ~/.config/openstack/prod-keystone-ca.crt "$U"
```

Any S3 client works the same way: endpoint `https://prod.ljalbinson.com:8080`, region `us-east-1`, path-style
addressing, the EC2 access and secret key, the prod CA as the CA bundle.

## Swift

The `openstack` client speaks Swift itself, with your Keystone token and the `object-store` URL from the catalog
(`https://prod.ljalbinson.com:8080/swift/v1/AUTH_<project id>`). The user needs the role `member` or `admin` in
the project (`rgw_keystone_accepted_roles`).

```
echo "hello from prod" > /tmp/hello.txt
openstack container create orphera-swift-test
openstack object create orphera-swift-test /tmp/hello.txt --name hello.txt
openstack object list orphera-swift-test
openstack object save orphera-swift-test hello.txt --file /tmp/hello.swift
openstack object delete orphera-swift-test hello.txt
openstack container delete orphera-swift-test
```

What RGW offers through Swift (no sign-in needed):

```
curl -s --cacert ~/.config/openstack/prod-keystone-ca.crt https://prod.ljalbinson.com:8080/swift/info | python3 -m json.tool | head -20
```

## Looking at it from the Ceph side

On tst0, as localadmin:

```
sudo cephadm shell -- ceph orch ls rgw                    # rgw.prod 3/3 (and the lab's rgw.orphera)
sudo cephadm shell -- ceph orch ps --daemon-type rgw
sudo cephadm shell -- ceph df | grep rgw                  # prod.rgw.* pools, apart from default.rgw.*
sudo cephadm shell -- radosgw-admin bucket list --rgw-realm=prod --rgw-zonegroup=prod --rgw-zone=prod
sudo cephadm shell -- radosgw-admin realm list            # "prod", and default_info empty
```

`radosgw-admin` needs the three `--rgw-…=prod` options for the prod data: without them it looks at the lab's
default zone.

## Cleaning up

```
aws --endpoint-url $E s3 rm s3://orphera-test --recursive
aws --endpoint-url $E s3 rb s3://orphera-test
openstack ec2 credentials delete $AK
openstack ec2 credentials list
rm -f /tmp/hello.* /tmp/big.*
```

The build's own round trips (`orphera-prod-rgw-api s3-cycle` on tst0) make and delete their EC2 credentials and
their bucket; anything left in `openstack ec2 credentials list` was made by hand. A secret key that has been
pasted anywhere (a chat, a ticket) should be deleted, not reused.

## Building and changing it

`utils/prod-build.sh --yes --only rgw` (after `skyline` in a full build). The `secrets` step makes
`prod/rgw/service` (the Keystone password of the user `rgw`) and, with `utils/prod-rgw-secrets.sh`, the
certificate and key `prod/rgw/server-crt` and `prod/rgw/server-key`. The `rgw` step applies haproxy (the
listener) and then `prod_rgw_cluster.scala` on tst0, checks that each control node reaches each daemon on 7443,
and ends with an S3 and a Swift round trip through the VIP.

New certificate (for example after adding a Ceph host to `PROD_RGW_NODES`, since the certificate names each host):

```
orphera secrets rm prod/rgw/server-crt
orphera secrets rm prod/rgw/server-key
utils/prod-rgw-secrets.sh
utils/prod-build.sh --yes --only rgw
```

The new pair is written to the config-key, which redeploys `rgw.prod`.

The RGW daemons live on the Ceph hosts, not on prod nodes: `utils/prod-shutdown.sh` and `prod-startup.sh` do not
touch them. They stop and start with the Ceph cluster (cephadm starts them with their hosts). After a cold start
of the prod cloud, the object store answers again once the control nodes' haproxy is up and the prod Keystone
answers.

## When it does not work

How the pieces fit, and what was learnt building it on Ceph 20.2.5 (Tentacle):

- **The certificate.** cephadm gives each daemon the frontend `beast ssl_port=7443
  ssl_certificate=config://rgw/cert/rgw.prod`: RGW reads one PEM, certificate and key, from that mon config-key
  when it starts. The description writes it from `/etc/orphera/rgw-prod/tls.pem`. cephadm's certificate manager
  (`ceph orch certmgr`) is not read for it, and `certificate_source` in the spec is refused. A daemon log line
  `ssl_private_key was not found: rgw/cert/rgw.prod` followed by `ERROR: failed initializing frontend` means the
  config-key is empty or wrong: the container shows as running but nothing listens on 7443.

  ```
  sudo cephadm shell -- ceph config dump | grep -E 'rgw_frontends'
  sudo cephadm logs --name <daemon from ceph orch ps> 2>&1 | grep -iE 'frontend|ssl|cert|error' | tail
  echo | openssl s_client -connect 10.10.5.12:7443 2>/dev/null | openssl x509 -noout -subject -issuer
  ```

- **A spec cephadm will not take.** `ceph orch apply -i` can refuse a spec (`ServiceSpec: __init__() got an
  unexpected keyword argument …`) and still exit 0. The apply step checks that `ceph orch ls` lists `rgw.prod`
  afterwards and fails with cephadm's message if not.

- **The default realm.** Ceph makes the first realm of a cluster its default realm, and an RGW with no realm (the
  lab's) would switch to that realm's zone at its next start. The description removes the default whenever it
  names `prod`; `radosgw-admin realm get-default` should say `No default realm is set`. If it ever names the prod
  realm, do not restart the lab RGW until it is removed again (apply the description).

- **Keystone.** The daemons reach the prod Keystone at `https://10.10.1.10:5000` and verify it with the prod CA,
  which the spec mounts into each daemon as its CA bundle. A 401 on every request, or the build's Swift round
  trip failing at the container create, points here: the Ceph hosts must reach the VIP (routes between
  10.10.5.0/24 and 10.10.1.0/24), and the options of `client.rgw.prod` must name the user `rgw` with the password
  `prod/rgw/service` (`ceph config dump | grep rgw.prod`).

- **haproxy.** `curl` through the VIP ending in `EOF` while the daemons answer on 7443 directly means the
  `rgw_api` listener is missing or its backends are down: apply `prod_mariadb_haproxy_keepalived.scala` and look
  at haproxy's status on the node holding the VIP.

- **Lab VMs.** The lab RGW's test (`NO_APPLY=1 manifests/test_rgw.sh`, run from scala0) needs the lab Keystone on tst6 and its
  Galera (tst3, tst4, tst5). After the lab VMs have been off, run `utils/galera-cold-start.sh` (with `--bootstrap`
  from the node with the highest recovered position when every node reports `seqno -1`) and restart
  `orphera-keystone.service` on tst6: its workers do not recover by themselves once the database is back. From
  scala0, `curl` to `https://tst6.ljalbinson.com:5000` needs `--cacert` with the lab CA (or `--insecure` for a
  quick look): scala0 does not trust it, and `curl -s` shows that only as `000`.
