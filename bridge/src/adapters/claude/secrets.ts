/**
 * Files whose current content must never reach the phone (diffs of writes and edits): credentials,
 * keys, tokens and shell histories, by name or by the directory they live in.
 */
const SECRET_FILE_RE =
  /(^|\/)(\.env(\..*)?|\.netrc|\.npmrc|\.pypirc|\.git-credentials|\.pgpass|\.vault-token|auth\.json|\.?credentials(\.json)?|application_default_credentials\.json|credentials\.tfrc\.json|[^/]*_history|id_(rsa|dsa|ecdsa|ed25519)[^/]*|[^/]*\.(key|pem|p12|pfx|keystore|jks))$|(^|\/)(\.(ssh|aws|gnupg|kube|docker|azure|terraform\.d)|\.config\/(gh|gcloud))\//i;

export function isSecretPath(p: string): boolean {
  return SECRET_FILE_RE.test(p.replace(/\\/g, '/'));
}
