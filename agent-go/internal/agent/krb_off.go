// SPDX-License-Identifier: Apache-2.0

//go:build !krb

package agent

import "errors"

// newKeytabVerifier: this agent was built without Kerberos support.
func newKeytabVerifier(string) (TicketVerifier, error) {
	return nil, errors.New("ORPHERA_KERBEROS is set, but this agent was built without Kerberos support " +
		"(make GOTAGS=krb)")
}
