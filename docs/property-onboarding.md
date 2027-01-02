# Property onboarding

See the [Admin handoff](roles/admin/FLOWS.md#review-property-onboarding) and [field visit](roles/onboarding/FLOWS.md). Apply the migrations using the existing migrate command. Keep the private media bucket, authentication and notification settings from the workspace deployment. Drafts live in `property_onboarding`. Creating, assigning, verifying or accepting a new draft does not insert an operational property. Activation creates the property and its managing membership together. For updates, acceptance compares the active profile with the original baseline under a row lock before replacing the name and the survey profile. It leaves unrelated operational settings, access instructions and listing content alone.

## API

Send the acting profile in `X-Reve-Context` and `X-Reve-Profile`. The authenticated login must still own it. Use role `onboarding` and omit `propertyId` when issuing an email or device invitation. Acceptance grants a place on the issuer's roster. The specialist can see only their assignments while the issuing Admin retains authority.

All paths below start with `/api/v1/onboarding`.

| Request | Purpose |
| --- | --- |
| GET collection or /{id} | List assigned visits or load one with its evidence index, profile, findings, stage, decisions and outstanding approvals. |
| POST collection | Create a draft with profile.name and a distinct areas array. Optionally supply an existing propertyId, specialistId, visit in RFC 3339 format and instructions. |
| POST /{id} | Send the current version and one action. Refresh on a 409. |
| PUT /{id}/captures/{uuid} | Send up to 2 MiB of JPEG bytes per request. Include area, sha256, total, offset, mode (photo, sparse or depth) and optional JSON measurements in the query. Preserve the capture UUID, bytes and metadata on retry. Resending the first chunk returns the next offset. |
| GET /{id}/captures/{uuid} | Read a synchronized original after an assignment and integrity check. |
| GET /{id}/model | Read the current self-contained glTF. Check verified and the digest before inspection. |

Use **assign** with specialistId, areas, instructions and an optional visit. **Save** records the profile and can append areas. Enter one area per room or accessible exterior. Include purpose and dimensions in rooms. **Message**, **request** and **return** carry a note. A request requires fresh evidence. A return requires correction and another inspection. **Cancel** withdraws the visit.

The native app downloads and decodes the verified model and sends **opened** with its model digest after inspection. **Submit** also checks the active session, actor, current version, stage, checkpoint count, unresolved findings, required areas, confirmed profile and partial uploads. The app checks unsent local files before enabling Finish visit. A server cannot observe a photograph that exists only on a disconnected device. A new synchronized photograph supersedes the previous verification and clears confirmation.

**Accept** records the Admin decision. **Activate** is a separate action for an accepted new property. **Approve** records exactly one milestone in note, either plan, cutaway or walkthrough. A worker can then validate the separate stage 22 manifest. No endpoint publishes a listing.

## Connected processing

1. Supply the same dedicated high-entropy service credential of at least 32 bytes as `REVE_RECONSTRUCTION_TOKEN` to the API and trusted worker through the deployment's secret store. Missing configuration disables worker access. Do not distribute the credential to apps.
2. In [reconstruct](https://github.com/reve-llc/reconstruct), build the SDK branch, provision the vision provider and use a dedicated, persistent, private `RECONSTRUCT_HOME`. Keep development Studio and historical studies in their own directories. Point `RECONSTRUCT_ENDPOINT` to the HTTPS origin followed by `/api/v1/onboarding/worker`. Run `./reconstruct connected`. Network access is outbound. The service sends originals to the configured provider.
3. A renewable five-minute lease protects one evidence revision. Expiry allows recovery and sets no deadline for verification. A replacement lease or revision prevents late writes. Keep the worker store for later milestone checks. Reconnect a stopped worker with the same store and investigate uncertain provider calls in Studio before retrying. The API trusts the authenticated worker to run the engine and verifies the source list, checkpoint receipt and embedded model format at the boundary.
4. A private geometry draft can appear at stage 15. Missing views and contradictions keep field completion blocked even after a walkthrough. An estimated direction never certifies a safe walking path. Cover inaccessible areas in the visit notes and discuss unresolved scope with the Admin.

## SDK maintenance

Reve vendors the Android module, browser viewer and Go transport contract from the framework, so a clean build needs no adjacent checkout. Compare with `scripts/check-reconstruction-sdk.sh /path/to/reconstruct`. Update the upstream SDK and these copies together. Both applications use the existing account, media and workspace controls.

Run `go test ./...` with `REVE_TEST_DATABASE_URL` pointing at a disposable PostgreSQL database. Tests use isolated schemas, synthetic photos, test storage and simulated receipts. Run the worker tests separately in the SDK repository. From android run `./gradlew :app:testDebugUnitTest :reconstruct:testDebugUnitTest :app:assembleDebug`. On hardware, test tracking loss, a dim room, an occluded doorway, a missed exterior, an offline restart and an interrupted upload. Check the same visit after Admin return, then test activation and independent release review.
