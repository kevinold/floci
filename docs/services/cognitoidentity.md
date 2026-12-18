# Amazon Cognito Identity

**Protocol:** JSON 1.1 (`X-Amz-Target: AWSCognitoIdentityService.<Action>`)
**Endpoint:** `http://localhost:4566/` (SigV4 service `cognito-identity`)

Cognito Identity is the federated identity pool API, distinct from the Cognito user pool
API (`cognito-idp`, documented in [Cognito](cognito.md)). Floci emulates the identity pool
management plane, identity ids (`GetId`), credentials (`GetCredentialsForIdentity`) and OpenID
tokens (`GetOpenIdToken`, `GetOpenIdTokenForDeveloperIdentity`).

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateIdentityPool` | Create a pool; returns the whole pool including tags |
| `DescribeIdentityPool` | Read a pool by id |
| `UpdateIdentityPool` | Replace a pool's configuration wholesale |
| `DeleteIdentityPool` | Delete a pool |
| `ListIdentityPools` | Page through pools, ordered by pool id |
| `SetIdentityPoolRoles` | Set the authenticated/unauthenticated roles and role mappings |
| `GetIdentityPoolRoles` | Read the roles and role mappings |
| `TagResource` | Add tags to a pool by ARN |
| `UntagResource` | Remove tags from a pool by ARN |
| `ListTagsForResource` | List a pool's tags |
| `SetPrincipalTagAttributeMap` | Map principal tags to user attributes for one provider |
| `GetPrincipalTagAttributeMap` | Read a provider's principal tag attribute map |
| `GetId` | Resolve or mint the identity id for a set of logins, or a new unauthenticated identity, linking the logins presented together |
| `GetCredentialsForIdentity` | Choose an identity's role and return an hour of its credentials |
| `GetOpenIdToken` | Return a 10-minute OpenID token for an identity of a pool with the classic flow |
| `GetOpenIdTokenForDeveloperIdentity` | Mint or reuse an identity id and return an RS512-signed OIDC JWT for a developer identity |
<!-- floci:actions:end -->

Pool ids use the AWS `<region>:<uuid>` format (`us-east-1:0f4a...`), and pool ARNs the
documented `arn:aws:cognito-identity:<region>:<account>:identitypool/<poolId>` form, so
callers that parse either get the same structure they would from AWS.

`UpdateIdentityPool` takes the full `IdentityPool` shape and replaces the stored pool with
it: a member the caller omits is reset to its default rather than carried over, matching
the AWS behaviour ("if you don't provide a value for a parameter, Amazon Cognito sets it to
its default value"). Roles, role mappings and principal tag attribute maps are set by their
own operations, are not part of the `IdentityPool` shape, and survive the replace.

`TagResource` writes into the same store as `IdentityPoolTags`, so a tag added by ARN is
visible on the next `DescribeIdentityPool` and vice versa.

`GetIdentityPoolRoles` returns `Roles` and `RoleMappings` as empty maps before
`SetIdentityPoolRoles` has run, never as null, so a provider read that dereferences them
does not crash.

`GetOpenIdTokenForDeveloperIdentity` looks up or mints a `{region}:{uuid}` identity id for
the `(DeveloperProviderName, developerUserIdentifier)` pair (or reuses an explicit
`IdentityId`) and returns an RS512-signed OIDC JWT with `iss`, `aud`, `sub`, `amr`, `iat`,
`exp`, and (when `PrincipalTags` are supplied) `https://aws.amazon.com/tags` claims. Relying
parties can fetch the AWS-shaped OIDC discovery document and public signing keys from
`/.well-known/openid-configuration` and `/.well-known/jwks_uri`.

`GetId` returns the identity the logins resolve to, linking any login presented with it
that no identity holds yet, or mints a `{region}:{uuid}` identity holding them all. With no
login it mints a new unauthenticated identity on every call, and only in a pool with
`AllowUnauthenticatedIdentities`. It refuses, with AWS's codes and messages, and before linking anything:

- an empty or oversized provider name or login token (`ValidationException`);
- a login of the pool's developer provider (`InvalidParameterException`): its users sign in
  through `GetOpenIdTokenForDeveloperIdentity`, which takes the developer's credentials;
- a login of a user pool, or of one of the pool's OpenID Connect providers, that is not a
  signed OpenID Connect identity token, whose `iss` names another provider, or that has
  expired (`NotAuthorizedException`);
- a user pool login that the user pool did not sign, or with no `aud`, as an access token has
  none (`NotAuthorizedException`);
- a login of a provider the pool is not configured with, or a user pool login issued to an app
  client the pool's provider entries do not name (`NotAuthorizedException`);
- logins that resolve to two identities, or a second user of a provider the identity already
  holds (`ResourceConflictException`).

AWS makes those token checks whatever `ServerSideTokenCheck` says. A user pool provider entry
with it set also asks the user pool about the token on every call, and a token whose user has
been signed out globally since it was issued, or disabled, or deleted, is refused with
`NotAuthorizedException` (`Token is inactive`). The keys of an OpenID Connect provider are on
that provider's servers, which Floci does not ask, so its tokens' signatures go unchecked.

A user pool's login may be keyed by the provider name AWS documents,
`cognito-idp.<region>.amazonaws.com/<user pool id>`, or by the `iss` of a Floci token without
its scheme; both name the same login, and logins of two users under the two names are refused
as two users of one provider. A login whose token carries no `sub`, such as a Facebook, Amazon
or Twitter access token or a SAML assertion, stands for its user by the token itself, as Floci
does not ask the provider whom it belongs to: the same token resolves to the same identity, and
a new token to a new one.

`GetCredentialsForIdentity` serves the enhanced flow. It checks the logins as `GetId` does, chooses
the role, has the role's trust policy read with the `aud`, `sub` and `amr` keys of
`cognito-identity.amazonaws.com`, and returns one hour of a session named
`CognitoIdentityCredentials` that every other service accepts. The role is:

- for a guest, the pool's `unauthenticated` role, limited by the scope-down policy AWS documents
  (read where [IAM enforcement](iam.md) is on);
- for a login with a `Token` role mapping, `CustomRoleArn` when the token's `cognito:roles` lists
  it, or else the token's `cognito:preferred_role`;
- for a login with a `Rules` role mapping, that of the first rule its claims match, or
  `CustomRoleArn` when a matching rule names it;
- otherwise the pool's `authenticated` role, unless the mapping's `AmbiguousRoleResolution` is
  `Deny`.

A pool with no role for the identity, or one whose trust policy does not let it in, answers
`InvalidIdentityPoolConfigurationException`. A developer's users sign in with the token of
`GetOpenIdTokenForDeveloperIdentity`, under the host of its `iss`.

`GetOpenIdToken` serves the basic (classic) flow with a token of 10 minutes, and only in a pool with
`AllowClassicFlow` and no role mappings.

Both take an identity by its id alone, so Floci keeps the ids of guests. A guest presented with a
login keeps its id, unless the login already has an identity, whose id is then the one returned.
The guest is then merged into that identity, and AWS documents a merged identity as disabled. A
client keeps sending the id it stored until an answer replaces it, so the merged id presented again
with a login the identity holds is answered as that identity, every time. Without a login it is
refused with `NotAuthorizedException`, as an identity that is no longer a guest. Both answers to a
merged id are inferred: AWS does not document them.
Principal tag attribute maps are stored, and not applied to the credentials.

## Not implemented

The remaining identity operations are absent and return `UnknownOperationException`:

`DescribeIdentity`, `ListIdentities`, `DeleteIdentities`, `UnlinkIdentity`,
`UnlinkDeveloperIdentity`, `LookupDeveloperIdentity`, `MergeDeveloperIdentities`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_COGNITOIDENTITY_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

aws cognito-identity create-identity-pool \
  --identity-pool-name my-pool \
  --allow-unauthenticated-identities

aws cognito-identity set-identity-pool-roles \
  --identity-pool-id us-east-1:... \
  --roles authenticated=arn:aws:iam::000000000000:role/authenticated

aws cognito-identity describe-identity-pool --identity-pool-id us-east-1:...

aws cognito-identity delete-identity-pool --identity-pool-id us-east-1:...
```
