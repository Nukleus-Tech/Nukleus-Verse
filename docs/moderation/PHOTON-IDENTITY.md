# Nukleus Verse meeting identity and moderation

## Status

The reported Unity topology is player-hosted Fusion Host/Client. Account selection in the participant list uses `GET /api/meeting/{meetingId}/participants`. Voice playback requires its own verified sender binding and permission. The backend enables Photon routes only with explicit configuration. The automated tests run against synthetic identities, PostgreSQL, MockMvc and simulated provider callbacks. The operator reports a single production deployment. Dashboard configuration, actual wire metadata and device results still require verification.

## Contract for Unity

1. Sign in through the existing backend and join or create the backend meeting first. Use the returned meeting UUID. Every client API below requires HTTPS and the user's current FULL `Authorization: Bearer <accessToken>`. Backend user IDs and report IDs are JSON integers (C# `long`). Photon identity strings and meeting IDs are UUID strings. Keep the backend bearer on backend HTTPS calls only.
2. Immediately before **each separate Photon connection**, POST `/api/meeting/{meetingId}/photon/tickets` with `{"channel":"fusion"}` or `{"channel":"voice"}`. Use the returned room, app version and region for that connection. HTTP 201 example:
   ```json
   {"channel":"fusion","roomName":"nv-fusion-e1d19e30-f195-47dc-9009-1c184bc5f71d","region":"eu","appVersion":"stage-1","ticket":"<redacted>","expiresAt":"2026-11-26T12:01:00Z"}
   ```
   Voice returns `nv-voice-<meetingId>` and a different ticket. Each ticket permits one redemption and one room admission within **60 seconds of issuance**, subject to continuing backend authorization. Issuing a replacement immediately removes the previous binding for that account, room and channel. This also applies to a second device on that same account. Request only the channel that is reconnecting. Discard superseded/out-of-order responses.
3. Fusion: on the staging Fusion AppId set the pinned region/version and `StartGameArgs.SessionName` to the returned Fusion room name. Pass Fusion's `AuthenticationValues` with `AuthType=Custom` and `SetAuthPostData(Dictionary<string,object> { ["ticket"] = ticket })` in `StartGameArgs.AuthValues`. Omit a client-assigned UserId. Voice: on the distinct staging Voice AppId set its own `AuthenticationValues` with the **Voice ticket**, same POST dictionary and custom auth type, before connecting. Set `FusionVoiceClient.UseFusionAuthValues=false`; configure or override the Voice room resolver to join the exact returned Voice room name. Enable publication of authenticated user IDs on both rooms. Start a fresh connect/create/join on recovery, with new auth values. Disable cached Photon-token rejoin, inactive actor TTL and transparent connection resumption for this integration.
4. GET `/api/meeting/{meetingId}/photon/bindings` returns HTTP 200 with admitted connections visible to a verified live meeting member.
   ```json
   {"bindings":[{"channel":"fusion","photonUserId":"2e49d818-e65a-44d8-99e9-cf2b91e906af","userId":42,"voiceActorNumber":null},{"channel":"voice","photonUserId":"bf671921-a5a2-4723-aa93-ebfa4b66ff10","userId":42,"voiceActorNumber":7}]}
   ```
   For Fusion Shared Mode, `MeetingParticipantIdentitySource.TryGetParticipantUserId` reads `runner.GetPlayerUserId(playerRef)` for the actual current runner/player and matches the exact alias against the Fusion rows. Bind participant UI to the actual player connection, including when looking up the owner of a network object. A name, RPC, avatar field or claimed ID cannot supply this evidence. In Client/Server mode Photon documents that only the server can read this mapping. Remote clients in that topology require a trusted dedicated server delivering its authoritative roster. A player-hosted relay is insufficient. That topology-specific relay is an outstanding integration if used.
5. For `TryGetVoiceUserId`, start from the incoming Photon remote voice link on the current Voice connection. Take its transport sender (`PlayerId` / actor number) and stream ID (`VoiceId`), look up that actor's published Photon UserId in the current room, and require **both** the actor number and UUID to match a Voice row. The backend records the creator actor or the actor confirmed by Photon's post-join hook. It does not infer an actor from Fusion. Tie the local binding to the current connection generation, actor, alias and stream ID. Remove it on stream removal, actor leave, disconnect, app background/reconnect or room change. An ambiguous/absent mapping, or an SDK that cannot establish the transport owner, yields no verified result.
6. GET `/api/meeting/{meetingId}/voice-permissions` returns `{"allowedUserIds":[42,75]}`. Play remote audio only when its current verified backend ID is allowed. Refresh bindings **and** permissions every two seconds and immediately after a block/unblock, connection change or participant change. Start muted. On failed, overdue or unauthorized refresh, discard stale permissions and mute. Invalidate outstanding reads before a block/reconnect/account switch; ignore superseded responses. A local block mutes immediately while the write is in flight. A remote listener learns a committed change on their next successful refresh. Responses use `Cache-Control: no-store` and `Vary: Authorization`. Unity controls speaker playback. Enforcing packet-level confidentiality against a modified client would require server-side media routing.
7. POST `/api/session/logout` with the FULL bearer, no body → 204. This revokes this backend session durably. Disconnect both Photon transports and clear local state on logout. Merely clearing a local bearer does not call the backend. Each roster read, redemption and admission rechecks membership, session scope/expiry/revocation, deletion epoch, pending deletion and account block in PostgreSQL. An established Photon transport has no automatic server kick in this implementation. The cooperating app removes stale audio/actions on refresh. An account requiring instantaneous transport eviction needs additional Photon capability.
8. Auth errors include 401 `USER_AUTHENTICATION_REQUIRED` or `SESSION_NOT_VERIFIED`, 403 for a blocked/restricted account or `ACTIVE_MEMBERSHIP_REQUIRED`, 400 `INVALID_CHANNEL` / `INVALID_REQUEST`, and 503 for unavailable verified-session/database integration. Disabled controllers are unavailable. Do not retry with anonymous Photon auth.

### Report and personal block

| Method and path | JSON body | Success |
| --- | --- | --- |
| POST `/reports` | `{"meetingId":"e1d19e30-f195-47dc-9009-1c184bc5f71d","targetUserId":42,"reason":"Harassment","comment":"Optional context"}` | 201 `{"reportId":123,"status":"RECEIVED"}` |
| GET `/me/blocked-users` | none | 200 `{"blockedUserIds":[42]}` |
| PUT `/me/blocked-users/{userId}` | none | 204, empty |
| DELETE `/me/blocked-users/{userId}` | none | 204, empty |

The session identifies the reporter/blocker. Reports require verified meeting attendance for both participants. The existing admin report queue receives the same numeric reportId. Reporting does not automatically ban anyone. Personal blocks are durable directed account preferences, and voice exclusion is bilateral whenever either edge exists. A third participant is unaffected. Unblock removes only the caller's edge. Live room membership, account eligibility, the opposite edge and verified identity still apply. Block APIs are account-wide; they require no meeting ID. Self-targets return 400, an unknown block target returns 404, and absent verified membership for reporting returns 403. The caller sees only their own outgoing block list.

## Current build and Cloud Run handoff

| Input | Fusion | Voice |
| --- | --- | --- |
| Unity build AppId | `9c9c2ac7-bf26-4414-bfce-44a80c5ac6af` | `fd53a52e-e228-43bd-9c04-d40567a4b3fe` |
| Expected Custom Auth URL for the existing service | `https://nukleus-verse-backend-407918012309.asia-south1.run.app/api/photon/fusion/auth` | `https://nukleus-verse-backend-407918012309.asia-south1.run.app/api/photon/voice/auth` |
| Expected webhook base on that same service | `/api/photon/fusion` | `/api/photon/voice` |
| Cloud Run secret reference | `nukleus-photon-fusion-webhook:1` | `nukleus-photon-voice-webhook:1` |

The shared Unity asset has fixed region `asia` and a blank AppVersion. Both connections apply the region and input AppVersion from their respective tickets. Choose a single explicit ticket AppVersion for this build, then establish its actual wire values on both SDK connections. The flags generator proposes `asia` as the backend region. The `eu` and `stage-1` contract examples above are synthetic.

1. Obtain the exact Fusion cloud identifier and both wire versions for the selected input version. The authenticated Fusion create webhook carries `Cloud`, `Region` and `AppVersion`; the Voice webhook carries `Region` and `AppVersion`. A build diagnostic may report the effective version used on each peer. Use provider support if the cloud identifier or webhook availability cannot be established from existing evidence. Share only these fields and redacted Dashboard settings. Verify both Custom Auth URLs and fail-closed options, all hooks listed below, and Voice `PathBeforeJoin` before opening access.
2. Check the existing Cloud SQL schema after the session and moderation migrations. This read-only query lists the expected Photon objects. Review the migration and its dependencies separately if anything is missing.

   ```sql
   SELECT to_regclass('public.photon_meeting_connections') AS connections,
          to_regclass('public.photon_eligible_sessions') AS eligible_sessions,
          EXISTS (SELECT 1 FROM pg_trigger
                  WHERE tgrelid = to_regclass('public.users')
                    AND tgname = 'photon_forget_left_meeting'
                    AND tgenabled IN ('O', 'A')) AS leave_trigger_enabled;
   ```

3. Verify that the Cloud Run **runtime service account** can access both pinned secret versions and that each Photon app is configured with its matching secret. For an approved release, generate the local flags file in PowerShell from the backend root. The four variables below stand for the values collected for this build.

   ```powershell
   ./tools/moderation/New-PhotonCloudRunFlags.ps1 -FusionCloudId $fusionCloudId -FusionWireVersion $fusionWireVersion -VoiceWireVersion $voiceWireVersion -TicketAppVersion $ticketAppVersion
   ```

   Review `target/photon-cloud-run-flags.yaml`. The script writes a local file and makes no network calls. Use its update-only maps in the operator's Cloud Run deploy/update step. For a CLI deployment the flag is `--flags-file=target/photon-cloud-run-flags.yaml`. If a trigger already supplies moderation flags, merge both maps by key in that deployment step. A source push alone does not apply local flags. Check which revision receives traffic after rollout.
4. On the approved revision, create once, request both tickets against that same meeting UUID and check for HTTP 201 on each. Then verify two approved test users can join the same room, matching Voice actor number and published UserId against the same binding, and verify block/unblock and a fresh ticket after reconnect. Record redacted outcomes. Keep unverified audio muted. A ticket 201 by itself establishes only backend issuance.

## Obtaining the three deployment values without Photon Support

Use an operator-controlled, synthetic account and a fresh private test meeting. The diagnostic revision requires the existing moderation, session and Photon schema. Stage the revised backend code first. Use an isolated revision URL and test apps where available. If the only Photon apps and build URL are shared with production, coordinate a maintenance window and record how to restore the prior Cloud Run traffic and both Dashboard configurations. Photon provider and webhook changes affect every client of those AppIds. Keep Custom Auth required, provider failures rejected and all admission hooks enabled.

1. Generate diagnostic flags from the backend root with `./tools/moderation/New-PhotonCloudRunFlags.ps1 -ProbeUser $testUserId -TicketAppVersion nv-1 -Region asia`. Supply the positive backend ID of the approved test user. This writes `target/photon-probe-flags.yaml` without deploying it. Apply it only to the revision containing the diagnostic implementation. Point both Photon apps at the matching backend URLs with the pinned, channel-specific webhook secrets.
2. Sign in with that test account, create the backend meeting once and attempt a fresh Fusion room. Ticket issuance can return 201. An authenticated Fusion create callback with a live single-use credential for the exact room emits one `Photon deployment observation` record and refuses admission. Read only its region, wireVersion, cloud and gameCloud. Verify the time matches the operator's attempt and the two cloud fields agree. If they differ, keep admission closed and investigate the game ID format.
3. Generate diagnostic flags again with the same test user plus `-FusionCloudId` and `-FusionWireVersion` from the observed record. Apply the revised flags, obtain fresh credentials and create a fresh Photon room (reusing the backend meeting where still active). Fusion now checks the exact pins. Voice room creation emits its own wireVersion once and refuses admission. Missing or invalid evidence never admits a connection.
4. Apply all three observed values with the test-user restriction first. Validate both HTTP 201 responses, genuine callbacks and room entry. For a two-account acceptance test, use an isolated environment or a coordinated release window. The normal flags generator requires all three pins and explicitly resets the test restriction to zero. Validate real playback, reconnect and two-device join on the release. The observations do not automatically change configuration. No extra migration is required.

### Enable Fusion while Voice is still in testing

With the verified Fusion cloud and wire version configured, set `NUKLEUS_PHOTON_FUSION_ALL_MEMBERS=true` (flags generator switch `-FusionAllMembers`). Keep the current positive `NUKLEUS_PHOTON_PROBE_USER` and Voice settings. All active meeting members with verified FULL sessions can obtain Fusion tickets and enter their meeting. Voice ticket requests by other accounts receive HTTP 403 (`PHOTON_TEST_ACCOUNT_REQUIRED`). Clients should continue the Fusion meeting with audio muted when Voice is unavailable. Set the Fusion flag to `false` to restore the test-account restriction for new Fusion credentials and admissions.

### Two-account Voice test

Use the primary account alone for the fresh Voice create observation. After verifying the callback's exact case-sensitive wire version, deploy code supporting `NUKLEUS_PHOTON_VOICE_PEER_USER`. Keep `NUKLEUS_PHOTON_PROBE_USER` set to the primary ID, pin `NUKLEUS_PHOTON_VOICE_WIRE_VERSION` and set `NUKLEUS_PHOTON_VOICE_PEER_USER` to the second approved numeric account ID (generator switch `-VoicePeerUser`). Keep the existing Fusion settings. The optional peer defaults to zero. A positive peer requires a distinct positive primary and an explicit Voice pin. No migration is needed.

Validate both roles with independent FULL sessions, fresh tickets, verified bindings and bilateral block/unblock across reconnects. Clear the peer to zero to return to primary-only Voice testing. Set both IDs to zero only for an approved unrestricted rollout with verified wire versions.

## Staging operator handoff

Use separate staging app IDs and a fresh room namespace. Apply the reviewed manual migration `src/main/resources/db/moderation/V20261126_01__photon_meeting_identity.sql` after the existing account-deletion session and moderation migrations. It adds a connection table with cascading foreign keys, a live eligibility view, and a trigger that removes old bindings on user room switches. Existing membership and report history are preserved. Verify verified end-user sessions and moderation first. Set these Spring environment variables in staging only:

| Environment variable | Value |
| --- | --- |
| NUKLEUS_PHOTON_ENABLED | true (default is off) |
| NUKLEUS_PHOTON_FUSION_APP, NUKLEUS_PHOTON_VOICE_APP | distinct staging Photon AppId UUIDs |
| NUKLEUS_PHOTON_FUSION_SECRET, NUKLEUS_PHOTON_VOICE_SECRET | independent high-entropy webhook secrets, minimum 32 characters, injected from staging's secret store |
| NUKLEUS_PHOTON_REGION, NUKLEUS_PHOTON_VERSION, NUKLEUS_PHOTON_CLOUD | fixed region, ticket input AppVersion and exact Fusion Cloud ID |
| NUKLEUS_PHOTON_FUSION_WIRE_VERSION, NUKLEUS_PHOTON_VOICE_WIRE_VERSION | exact case-sensitive webhook AppVersion for each app; each defaults to the ticket input version for existing configurations |

- On **each** Dashboard app, enable only the Custom Authentication provider for this identity system. Set the HTTPS URL to `<staging>/api/photon/fusion/auth` or `<staging>/api/photon/voice/auth`. Disable anonymous clients and acceptance when the provider is unavailable. The client's POST body is `{"ticket":"<redacted>"}`. The handler redeems that app's one-time credential and returns Photon Custom Auth `{"ResultCode":1,"UserId":"<fresh UUID>","AuthCookie":{"proof":"<redacted>"}}` or `{"ResultCode":2,"Message":"Denied"}`. Do not expose auth cookies, tickets, secrets or bearers via properties, logs, analytics or crash reports.
- Fusion Webhooks: base URL `<staging>/api/photon/fusion`; set `WebHookSecret` to the staging Fusion hook secret; enable `WebHookEnableOnCreate`, `WebHookEnableOnJoin`, and `WebHookEnableOnLeave`. Use the server's `X-SecretKey` header. Disable client-selectable alternate callback URLs. `/game/create` checks the assigned UUID, auth cookie, AppId, AppVersion, cloud, region and exact room/game names. Fusion's game ID must be `<cloud>:<region>:<returned-room-name>`. `/game/join` rechecks that canonical game ID. The creator is admitted by create with no subsequent join hook. Denial is HTTP 400. Leave invalidates only the matching connection.
- Voice Realtime Webhooks: base URL `<staging>/api/photon/voice`; configure `CustomHttpHeaders` with `X-SecretKey` set to the Voice hook secret. Set PathCreate=`create`, PathBeforeJoin=`before-join`, PathJoin=`join`, PathLeave=`leave`, PathClose=`close`. Use `IsPersistent=true` and configure both create and close so room creation is gated. Set `AsyncJoin=false`, room/player TTL to zero and disable state loading. Use explicit create/join of fresh rooms; the backend denies `Type=Load`. The close acknowledgement saves no room content. Require hooks on every app room, authenticated IDs published and a unique check on user ID at entry. Verify that Voice delivers the secure AuthCookie on both create and before-join. Room creation records Photon creator actor 1; a noncreator appears in the roster only after its post-join ActorNr arrives. Voice denial uses nonzero ResultCode, success uses zero. Where PathBeforeJoin is unavailable, obtain support from Photon before rollout. A post-join notification alone cannot gate entry.
- If a callback response is lost after a successful admission commit, subsequent attempts with that credential are denied. Reconnect with a new ticket. Grant rotation and leave handling use the connection UUID, so a late event for an old connection cannot delete its replacement.
- Check actual SDK wire version, region/cloud string, hook subscription, hook ordering, room naming and published user IDs with redacted staging observations. Use a separate staging build/config so legacy rooms do not accidentally enter this namespace. Confirm every create/join path fails closed during provider outage and when auth/cookie evidence is absent. No production activation until coordinated.

### Release evidence required

On Android–Quest, iOS–Quest and Android–iOS, use synthetic A/B/C. Verify two distinct Photon aliases for A map to the same backend ID, even when actor numbers differ or are reused after reconnect. Report B and match the exact report ID in the staging admin queue. Block A→B during speech, confirm both directions mute within the polling window while C remains audible, rejoin and recheck, then unblock. Repeat while B→A independently exists. Test logout, token expiry, pending deletion, server refusal of wrong-room or expired credentials, anonymous connection rejection, and muted startup/provider outage. Record platform versions, topology, sanitized statuses, time and outcomes. Physical device playback, Dashboard settings, and deployment are independently required evidence.

Protocol references: [Fusion authentication](https://doc.photonengine.com/fusion/v2/manual/connection-and-matchmaking/authentication/custom-authentication), [Fusion room webhooks](https://doc.photonengine.com/fusion/v2/manual/advanced/webhooks), [Realtime Voice webhooks](https://doc.photonengine.com/realtime/v5/gameplay/web-extensions/webhooks), [NetworkRunner.GetPlayerUserId](https://doc-api.photonengine.com/en/fusion/current/class_fusion_1_1_network_runner.html), [Voice for Fusion](https://doc.photonengine.com/voice/v2/getting-started/voice-for-fusion).

