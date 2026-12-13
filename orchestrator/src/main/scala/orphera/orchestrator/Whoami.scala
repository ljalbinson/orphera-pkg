// SPDX-License-Identifier: Apache-2.0

package orphera.orchestrator

/** `orphera whoami`: what each agent says about who it took this caller to be
  * and what it decided (docs/KERBEROS-AUTHZ-DESIGN.md). The agent puts the
  * words of its own log line in the response trailers (`Auth.WhoKey`) of every
  * call it has accepted the token for, refused calls included, so the answer to
  * a harmless `GetVersion` shows the certificate, the ticket, the groups and
  * the roles as the agent sees them: the first thing to look at when a call is
  * refused.
  */
object Whoami:

  /** The agent's words, or why there are none. */
  final case class Answer(who: Option[String], failure: Option[String])

  def line(node: String, answer: Answer): String =
    (answer.who, answer.failure) match
      case (Some(who), _)    => s"[$node] $who"
      case (None, Some(why)) => s"[$node] no answer: $why"
      case (None, None)      =>
        s"[$node] the agent answered but does not say who it sees " +
          "(an agent older than 0.1.240): see its journal, or run with ORPHERA_KERBEROS=1 after updating it"
