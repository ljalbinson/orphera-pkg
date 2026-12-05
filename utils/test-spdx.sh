#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tests utils/spdx.sh in a scratch git repository: the check finds files without a header, exempt globs and
# files that already have one are left alone, --apply adds the header after a shebang or a yaml-language-server
# modeline and keeps CRLF line ends, and a file of a type with no comment rule is reported.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d) && trap 'rm -rf "$T"' EXIT
fail=0
ok()   { echo "ok: $1"; }
bad()  { echo "FAIL: $1"; fail=1; }
t()    { if eval "$2"; then ok "$1"; else bad "$1"; fi; }

mkdir -p "$T/utils" && cp "$here/spdx.sh" "$T/utils/"
cd "$T" || exit 1
git init -q
printf '# the exempt list\nutils/spdx-exempt.txt\nREADME.md\ndocs/**\ndata/*.json\n' >utils/spdx-exempt.txt
mkdir docs data
printf '#!/bin/bash\necho hi\n' >a.sh
printf '# yaml-language-server: $schema=x\nnodes: []\n' >b.yaml
printf 'package x\n' >c.go
printf 'object A\n' >d.scala
printf 'plain: 1\r\nb: 2\r\n' >e.yaml
printf 'all:\n' >Makefile
printf '# SPDX-License-Identifier: MIT\nx\n' >f.sh
echo x >README.md; echo x >docs/deep.txt; echo '{}' >data/x.json
git add -A && git -c user.email=a@b -c user.name=n commit -qm x

out=$(utils/spdx.sh --check 2>&1); rc=$?
t "check fails and names the files without a header" '[ $rc -eq 1 ] && grep -q "missing SPDX header: a.sh" <<<"$out" && grep -q "missing SPDX header: Makefile" <<<"$out"'
t "exempt globs and files with a header are not named" '! grep -q "f.sh\|README\|deep.txt\|data/x.json" <<<"$out"'
out=$(utils/spdx.sh --dry-run 2>&1)
t "dry run lists and changes nothing" 'grep -q "would add header: c.go" <<<"$out" && [ "$(head -n 1 c.go)" = "package x" ]'
utils/spdx.sh --apply >/dev/null 2>&1
t "a shebang stays first" '[ "$(sed -n 1p a.sh)" = "#!/bin/bash" ] && [ "$(sed -n 2p a.sh)" = "# SPDX-License-Identifier: Apache-2.0" ]'
t "a yaml-language-server line stays first" '[ "$(sed -n 2p b.yaml)" = "# SPDX-License-Identifier: Apache-2.0" ]'
t "// header and a blank line for Go and Scala" '[ "$(sed -n 1p c.go)" = "// SPDX-License-Identifier: Apache-2.0" ] && [ -z "$(sed -n 2p c.go)" ] && [ "$(sed -n 3p d.scala)" = "object A" ]'
t "CRLF stays CRLF" '[ "$(sed -n 1p e.yaml | od -c | grep -c "\\\\r")" -eq 1 ] && [ "$(sed -n 2p e.yaml | tr -d "\r")" = "plain: 1" ]'
t "a file that had a header is unchanged" '[ "$(sed -n 1p f.sh)" = "# SPDX-License-Identifier: MIT" ] && [ "$(wc -l <f.sh)" -eq 2 ]'
t "after --apply the check passes" 'utils/spdx.sh --check >/dev/null 2>&1'
printf 'data' >g.json; git add g.json
out=$(utils/spdx.sh --check 2>&1); rc=$?
t "a file type with no rule is an error" '[ $rc -eq 1 ] && grep -q "no rule for g.json" <<<"$out"'
exit $fail
