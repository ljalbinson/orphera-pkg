// SPDX-License-Identifier: Apache-2.0

package agent

import (
	"strings"
	"testing"
)

func TestWhoTextAllowedAndRefused(t *testing.T) {
	ok := WhoText(Decision{Allow: true, Who: "operator=alice role=viewer krb=alice@R.COM groups=a,b as viewer"})
	if ok != "operator=alice role=viewer krb=alice@R.COM groups=a,b as viewer allowed" {
		t.Fatalf("allowed: %q", ok)
	}
	no := WhoText(Decision{Who: "no client certificate", Why: "no client certificate, so no role"})
	if no != "no client certificate REFUSED: no client certificate, so no role" {
		t.Fatalf("refused: %q", no)
	}
}

func TestWhoTextIsPrintableAsciiAndShort(t *testing.T) {
	got := WhoText(Decision{Allow: true, Who: "client=CN=J\u00fcrgen\tx\n"})
	for _, r := range got {
		if r < 0x20 || r > 0x7e {
			t.Fatalf("not printable ASCII: %q", got)
		}
	}
	if !strings.Contains(got, "J?rgen?x?") {
		t.Fatalf("odd characters should become ?: %q", got)
	}
	long := WhoText(Decision{Who: strings.Repeat("x", 5000), Why: "y"})
	if len(long) != 1000 {
		t.Fatalf("length %d, want 1000", len(long))
	}
}
