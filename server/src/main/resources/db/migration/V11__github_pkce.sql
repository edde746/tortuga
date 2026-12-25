-- GitHub web sign-ins carry PKCE (RFC 7636; protocol in shared/…/sync/api/Auth.kt: HandoffStartRequest): the server draws
-- a verifier for each flow, the app puts its challenge in GitHub's authorize URL, and the code exchanges only with the
-- verifier and the redirect_uri that URL carried. Both are null for an app from before, which sends neither. The verifier
-- opens nothing without the code, which is sealed, and the client secret, which isn't in this database.
ALTER TABLE github_handoffs
    ADD COLUMN code_verifier text,
    ADD COLUMN provider_redirect_uri text;
