// SPDX-License-Identifier: Apache-2.0

package orphera.agent

import cats.effect.*

import fs2.grpc.syntax.all.*

import io.grpc.ServerInterceptors
import io.grpc.netty.shaded.io.grpc.netty.{GrpcSslContexts, NettyServerBuilder}
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth

import orphera.common.{AgentFs2Grpc, Auth}

object Main extends IOApp.Simple:

  def run: IO[Unit] =
    Auth.requireToken(sys.env.get("ORPHERA_TOKEN")) match
      case Left(why) =>
        IO.println(why) >>
          IO.raiseError(new RuntimeException("no usable ORPHERA_TOKEN"))
      case Right(token) =>
        val problem = TlsFiles.policyProblem
        Kerberos.fromEnv(sys.env.get) match
          case Left(why) =>
            IO.println(s"Refusing to start: $why") >>
              IO.raiseError(new RuntimeException(why))
          case Right(krb) =>
            problem
              .orElse(
                Kerberos.policyProblem(
                  AuthInterceptor
                    .readPolicy(
                      AuthInterceptor.PolicyPath,
                      AuthInterceptor.RevokedPath
                    )
                    .map(_._1),
                  krb
                )
              ) match
              case Some(why) =>
                IO.println(why) >> IO.raiseError(new RuntimeException(why))
              case None => start(token, krb)

  private def start(token: String, krb: Option[Kerberos]): IO[Unit] =
    TlsFiles.choose match
      case None =>
        IO.println(TlsFiles.Missing) >>
          IO.raiseError(new RuntimeException("no TLS certificate"))
      case Some((certFile, keyFile)) => serve(token, krb, certFile, keyFile)

  private def serve(
      token: String,
      krb: Option[Kerberos],
      certFile: java.io.File,
      keyFile: java.io.File
  ): IO[Unit] =
    // With tls/ca.crt, a caller must also present a client certificate signed
    // by that CA (see TlsFiles.clientCa).
    val clientCa = TlsFiles.clientCa
    val sslContext = clientCa
      .fold(GrpcSslContexts.forServer(certFile, keyFile))(ca =>
        GrpcSslContexts
          .forServer(certFile, keyFile)
          .trustManager(ca)
          .clientAuth(ClientAuth.REQUIRE)
      )
      .build()
    val clientAuthNote = clientCa.fold("")(ca =>
      s"; client certificates required, signed by ${ca.getPath}"
    ) + krb.fold("")(k =>
      s"; Kerberos tickets for realm ${k.realm} are checked (what they allow is the policy's kerberos_mode)"
    )

    for
      _ <- NetworkReloader.initKnownGood()
      pending <- Ref.of[IO, Map[String, Fiber[IO, Throwable, Unit]]](Map.empty)
      service = new AgentServiceImpl(pending)

      _ <- AgentFs2Grpc
        .bindServiceResource[IO](service)
        .flatMap { bound =>
          NettyServerBuilder
            .forPort(50051)
            .sslContext(sslContext)
            .addService(
              ServerInterceptors
                .intercept(bound, new AuthInterceptor(token, kerberos = krb))
            )
            .resource[IO]
        }
        .use { server =>
          IO.println(
            s"Orphera Agent listening on 50051 (TLS, ${certFile.getPath}$clientAuthNote)"
          ) >>
            IO.blocking(server.start()) >>
            IO.never
        }
        .guarantee(IO.println("Agent shutting down"))
    yield ()
