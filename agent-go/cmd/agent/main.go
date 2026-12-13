// SPDX-License-Identifier: Apache-2.0

// Command agent is the Orphera agent written in Go. It serves the same gRPC
// protocol as the Scala agent, on the same port, with the same token and
// certificates, so it can stand in for it on a node.
package main

import (
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"os"
	"os/signal"
	"syscall"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"

	"github.com/ljalbinson/orphera-pkg/agent-go/internal/agent"
	"github.com/ljalbinson/orphera-pkg/agent-go/internal/pb"
)

// version is set at build time: -ldflags "-X main.version=$(cat ../VERSION)".
var version = "dev"

const port = 50051

func main() {
	if len(os.Args) > 1 && (os.Args[1] == "--version" || os.Args[1] == "-v") {
		fmt.Println(version)
		return
	}
	if len(os.Args) > 1 && os.Args[1] == "--print-facts" {
		agent.PrintFactsForComparison(os.Stdout)
		return
	}
	if err := run(); err != nil {
		fmt.Println(err)
		os.Exit(1)
	}
}

func run() error {
	t, set := os.LookupEnv("ORPHERA_TOKEN")
	token, err := agent.RequireToken(t, set)
	if err != nil {
		return err
	}
	krb, err := agent.KerberosFromEnv(os.Getenv)
	if err != nil {
		return err
	}
	agent.EnableKerberos(krb)
	certFile, keyFile, ok := agent.ChooseCert()
	if !ok {
		return fmt.Errorf("%s", agent.MissingCertMessage)
	}
	cert, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return fmt.Errorf("cannot load TLS certificate %s: %w", certFile, err)
	}

	agent.Version = version
	svc := agent.NewService()
	svc.Init()

	if why := agent.KerberosPolicyProblem(agent.ReadPolicyFiles(agent.PolicyPath, agent.RevokedPath), krb); why != "" {
		//lint:ignore ST1005 printed to the operator as a sentence, as by the Scala agent
		return errors.New(why)
	}
	if _, err := os.Stat(agent.PolicyPath); err == nil {
		if _, mutual := agent.ClientCA(); !mutual {
			//lint:ignore ST1005 printed to the operator as a sentence, as by the Scala agent
			return errors.New("Refusing to start: this node has an access policy (/etc/orphera-agent/policy) but does not " +
				"require client certificates (no tls/ca.crt), so there is no caller role to check. From the " +
				"orchestrator run: orphera issue-certs --nodes <this node> --client-auth, or remove the policy: " +
				"orphera issue-policy --nodes <this node> --remove")
		}
	}

	caFile, mutual := agent.ClientCA()
	if !mutual {
		caFile = ""
	}
	tlsConf, err := agent.ServerTLSConfig(cert, caFile)
	if err != nil {
		return err
	}
	clientAuthNote := ""
	if mutual {
		clientAuthNote = "; client certificates required, signed by " + caFile
	}
	opts := append(agent.AuthInterceptors(token), grpc.Creds(credentials.NewTLS(tlsConf)))
	server := grpc.NewServer(opts...)
	pb.RegisterAgentServer(server, svc)

	lis, err := net.Listen("tcp", fmt.Sprintf(":%d", port))
	if err != nil {
		return err
	}

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		<-stop
		fmt.Println("Agent shutting down")
		done := make(chan struct{})
		go func() { server.GracefulStop(); close(done) }()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			server.Stop()
		}
	}()

	if krb != nil {
		clientAuthNote += "; Kerberos tickets for realm " + krb.Realm + " are checked (what they allow is the policy's kerberos_mode)"
	}
	fmt.Printf("Orphera Agent listening on %d (TLS, %s%s)\n", port, certFile, clientAuthNote)
	return server.Serve(lis)
}
