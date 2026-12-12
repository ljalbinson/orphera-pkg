// SPDX-License-Identifier: Apache-2.0

//go:build krb

package agent

import (
	"errors"
	"fmt"
	"time"

	"github.com/jcmturner/gokrb5/v8/keytab"
	"github.com/jcmturner/gokrb5/v8/messages"
	"github.com/jcmturner/gokrb5/v8/service"
)

// keytabVerifier checks AP-REQs against a keytab with gokrb5, which keeps its
// own replay cache of authenticators it has seen. Built only with -tags krb,
// so that a build without the gokrb5 module (go get
// github.com/jcmturner/gokrb5/v8) is unchanged.
type keytabVerifier struct{ settings *service.Settings }

func newKeytabVerifier(path string) (TicketVerifier, error) {
	kt, err := keytab.Load(path)
	if err != nil {
		return nil, fmt.Errorf("cannot read the keytab %s: %w", path, err)
	}
	return &keytabVerifier{settings: service.NewSettings(kt,
		service.MaxClockSkew(5*time.Minute),
		service.DecodePAC(false),
	)}, nil
}

func (v *keytabVerifier) Verify(apReq []byte) (string, error) {
	var req messages.APReq
	if err := req.Unmarshal(apReq); err != nil {
		return "", fmt.Errorf("cannot read the AP-REQ: %w", err)
	}
	ok, creds, err := service.VerifyAPREQ(&req, v.settings)
	if err != nil {
		return "", err
	}
	if !ok || creds == nil {
		return "", errors.New("the AP-REQ did not verify")
	}
	return creds.UserName() + "@" + creds.Domain(), nil
}
