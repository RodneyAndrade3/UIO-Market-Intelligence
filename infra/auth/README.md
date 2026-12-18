# Supabase OAuth/OIDC configuration

MS-01 trusts Supabase's issuer/JWKS, including for Google and Microsoft login.
Do not replace `SUPABASE_ISSUER` with Google's or Entra's issuer. Provider client
secrets belong only in Supabase's provider settings and the provider's credential
manager. No Google/Entra client secret, Graph token or administrator key belongs in
Vite, Compose build arguments, Git, screenshots, issue descriptions or logs.
Use the existing Free project; do not activate billing, trials or paid SSO.

## Redirect allowlists

There are two different callbacks. Configure each explicitly:

| Setting | Development value |
| --- | --- |
| Supabase Auth Site URL | `http://localhost:3000` |
| Supabase Auth additional Redirect URLs | `http://localhost:3000/access/callback` |
| Google authorized JavaScript origin | `http://localhost:3000` |
| Google authorized redirect URI | `https://<project-ref>.supabase.co/auth/v1/callback` |
| Entra Web redirect URI | `https://<project-ref>.supabase.co/auth/v1/callback` |

For the configured development project, `<project-ref>` is
`ienrnxklzszylovomywh`. Its exact application callback has been saved in Supabase.
Use localhost consistently; `127.0.0.1`, other ports and preview hosts are not
implicitly approved. Add an exact HTTPS origin/application callback for each
separately approved deployment. Do not use broad wildcards or user-supplied `next`
redirects. Leave experimental SDK flow-id redirects disabled so exact matching
does not require wildcard query strings. The app accepts only root fallback and
`/access/callback`, scrubs credentials immediately and delegates PKCE to Supabase.

## Google

In Google Auth Platform, select the dedicated `uio-market-intelligence-dev`
project. Configure application branding/support contact and an External testing
audience with approved pilot test users. Register a Web application client with
the origin and provider callback above. Use only the standard sign-in identity
scopes: `openid`, email and profile; no Gmail/Drive or offline access.
Enter the client ID and client secret directly in Supabase's Google provider
settings, then enable/save the provider. Never enable “skip nonce checks” or
unverified email options to make a demonstration pass. The app discovers enabled
providers from Supabase's public Auth settings; no redeploy embeds credentials.

## Microsoft and institutional Entra ID preparation

Register an application in a directory where the operator has permission, with
the Web provider callback above. For general Microsoft login, supported account
types must include the intended organizational/personal accounts; use Supabase's
Azure provider tenant URL `https://login.microsoftonline.com/common` only with
the matching registration. A personal account validates basic OAuth only.

For the institutional pilot, obtain authorized registration/consent in the
institution's actual Entra tenant and record its trusted tenant ID separately.
Select the appropriate organizational account type and configure the Azure tenant
URL as `https://login.microsoftonline.com/<institution-tenant-id>`. Do not infer
membership from an `@uce.edu.ec` email, or treat public discovery as proof of
administrative permission. A tenant-specific provider configuration replaces the
general Azure tenant setting; review the intended audience before changing it.

Merge [the optional claims fragment](entra-optional-claims.json) into the Entra
application manifest, preserving unrelated existing settings. It requests email
and `xms_edov` so Supabase can determine Microsoft's email-verification status.
Do not allow unverified email domains. The client requests the `email` scope
required by Supabase; retain only sign-in identity permissions, without Graph
mail/files/directory-write permissions or application roles. Review any portal
default permissions and consent prompts before enabling the application.
Create a bounded-lifetime client secret and put its **value**, not secret ID,
directly into Supabase's Azure provider settings with the client ID/tenant URL.
Keep its rotation deadline in the operator's credential manager.

SAML is outside SCRUM-21's implementation. Institutional Active Directory access
remains pending until authorized institutional account/tenant evidence exists and
the instructor confirms whether OIDC is acceptable for RI-013. Do not mark that
requirement satisfied by a personal Microsoft account or a basic OAuth test.

## Public enrollment rollout (SCRUM-58 to SCRUM-61)

Use the existing registrations. Check that each intended environment has its
own authorized Supabase redirect on the provider and its exact web callback
in Supabase. Keep the previously approved UCE audience. Before enabling public
Microsoft enrollment, verify the supported account types in Entra, tenant URL
and verified-email claim settings above. Expanding the public audience needs
an appropriate registration and explicit review of the institutional pilot.

MS-01 accepts the current verified provider identity from Supabase only.
An approved user signs in through the normal account lookup. A new user needs
an enabled provider and an unambiguous, confirmed identity. For social signup
also require a fixed UTC launch time, an explicit verified-email boolean and
the provider email matching the email in the verified user record. Missing
claims require review. Neither the email domain nor the role in browser data
grants study access. Test the first login, denial, repeat login, sign-out and
revocation for each provider with separate synthetic users before broad rollout.

## Invitation-only pilot approval and acceptance

Keep public signup and manual identity linking disabled. Supabase can
[automatically link same-email identities](https://supabase.com/docs/guides/auth/auth-identity-linking);
this is not application approval. MS-01 requires the exact trusted provider identity
set to have been approved in `accounts_db`, together with active/verified account
status and local roles. A changed set fails closed until explicit review, including
for an already approved email/password account. Never call `linkIdentity()` or
provision a local mapping from email equality.

Approve the primary UUID from `auth.identities.id` through the trusted admin
view. The Auth `/user` JSON exposes this UUID as `identity_id`; its JSON `id`
is the provider's subject and must never substitute for the approval UUID.
See the [Auth identity serialization contract](https://github.com/supabase/auth/blob/master/internal/models/identity.go).

For each enabled provider, demonstrate a real redirect, consent/cancellation,
callback, approved protected access and logout. Check an authenticated but
unapproved identity remains denied; approve only after authorized identity review.
Observe provider expiry/renewal separately from isolated token tests. Unit tests
and SDK PKCE interoperability tests do not prove a live Google or Microsoft login.
Keep provider registration/consent and institutional prerequisites pending in the
PR when unavailable. Basic invited-account login remains independent.

References: [Google setup](https://supabase.com/docs/guides/auth/social-sign-in/auth-google),
[Microsoft setup](https://supabase.com/docs/guides/auth/social-sign-in/auth-azure),
[redirect configuration](https://supabase.com/docs/guides/auth/redirect-urls).
