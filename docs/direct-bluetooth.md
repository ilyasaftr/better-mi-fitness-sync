# Direct Bluetooth research and supported devices

Status: research notes, saved 2026-12-21. Direct Bluetooth is not in a
release yet. The earlier experimental branch `feat/direct-ble-pairing`
(PR #89) will not be used as the base for this feature; a future
implementation should start fresh from these notes. This table describes
direct Bluetooth only. Cloud sync works with any device Mi Fitness syncs to
Mi Cloud, regardless of this table.

Device families below are derived from Xiaomi's own product catalog
(`product/get_config_info_by_category`, all six regions merged, fetched
2026-12-21), not from manual testing. Tiers say how much evidence backs each
row. A device being in the catalog proves Xiaomi sells it as a BLE/dual-mode
wearable; it does not prove this app can authenticate to it or parse its
activity files.

## Tiers

- **Tested**: proven on real hardware by the maintainer, end to end
  (connect, authenticate, fetch, parse, write to Health).
- **Community-tested**: a user report with a diagnostics file showing the
  same end-to-end result on that model.
- **Expected to work**: same catalog family and generation as a tested
  device (dual-mode/BLE, default FE95 service). Untested; may need fixes.
- **Might work**: older BLE generation. Transport looks compatible, but the
  authentication generation and activity-file format are unverified and may
  differ.
- **Not supported yet**: known blocker in the current implementation.
- **Not supported**: different platform/protocol family; no plans implied.

## Bands

| Device | Tier | Notes |
|---|---|---|
| Xiaomi Smart Band 10 | Tested | iOS proven end to end. Android direct Bluetooth not yet proven on hardware. Ceramic/Glimmer/NFC variants share the family but are untested. |
| Xiaomi Smart Band 10 Pro | Expected to work | |
| Xiaomi Smart Band 11 (incl. Active, NFC, Ceramic, Unibody) | Expected to work | |
| Xiaomi Smart Band 9 / 9 Pro | Expected to work | BLE V2 framing. 9 Active untested. |
| Xiaomi Smart Band 8 Pro | Expected to work | Dual-mode; BLE V2 framing expected. |
| Xiaomi Smart Band 8 | Not supported yet | BLE V1 framing (0051-0053, AES-CCM); current branch implements BLE V2 framing (005E/005F, AES-CTR) only. Auth handshake is the same. |
| Xiaomi Smart Band 7 Pro | Not supported yet | BLE V1 framing, same blocker as Band 8. |
| Redmi Smart Band 3 / 4 | Expected to work | |
| Redmi Smart Band 2, Redmi Smart Band Pro | Not supported yet | BLE V1 framing. |
| Mi Smart Band 4C, Redmi Band, Redmi Smart Band | Not supported yet | Private GATT UUIDs in catalog, not the default FE95 service. |
| Mi Smart Band 5 / 6, Xiaomi Smart Band 7 | Not supported | Huami legacy protocol family. |

## Watches

| Device | Tier | Notes |
|---|---|---|
| Redmi Watch 4 / 5 / 6 | Expected to work | Dual-mode; some watches drop BLE when the phone reports Android during auth, untested. |
| Xiaomi Watch S3 / S4 / S5 | Expected to work | eSIM variants untested. |
| Redmi Watch 3 | Might work | BLE V1 framing on 3 Active; base model unverified. |
| Xiaomi Watch S2, Watch H1 | Might work | No implementation evidence found either way. |
| Xiaomi Watch S1 | Not supported yet | BLE V1 framing. |
| Xiaomi Watch Color 2 | Might work | Predecessors are cleartext legacy; unverified. |
| Redmi Watch 2 / 2 Lite, POCO Watch | Not supported yet | BLE V1 framing (POCO inferred as Redmi Watch 2 rebrand). |
| Xiaomi Watch 5 | Not supported | Wear OS watch; Xiaomi protocol over Bluetooth Classic/SPP, needs auth key plus registered phone Device ID. Not a BLE target, especially on iOS. |
| Xiaomi Watch 6 | Might work | Catalog dual-mode watch; no implementation evidence yet. |
| Mi Watch Lite, Mi Watch Color (Sport), Mi Watch Revolve (Active), Redmi Watch (1st gen) | Not supported yet | Private GATT UUIDs in catalog. |
| Mi Watch and other Wear OS watches | Not supported | Wear OS platform, different sync path. |

## How a device moves up a tier

1. Pair the device with Mi Fitness once (Xiaomi creates the auth key; this
   app cannot mint one for a brand-new device).
2. Try direct Bluetooth in the app.
3. Open an issue with the diagnostics file (Settings, Share diagnostics)
   and say which metrics arrived in Health.
4. A model becomes Community-tested only with that evidence. Unknown stays
   unknown; nothing is promoted by similarity alone.

---

# Registry design

Goal: one source of truth in code for "what is this device, what do we
expect from it, and what evidence backs that", generated from Xiaomi's
catalog where possible and hand-curated where evidence is ours.

## Shape

Shared Kotlin in `miclient` (commonMain), no platform code:

```kotlin
enum class DeviceTier { TESTED, COMMUNITY_TESTED, EXPECTED, MIGHT_WORK,
                        NOT_SUPPORTED_YET, NOT_SUPPORTED }

enum class Transport { FE95, PRIVATE_UUID, HUAMI, WEAR_OS, UNKNOWN }

data class DeviceProfile(
    val model: String,            // catalog model code, e.g. miwear.watch.o66gl
    val name: String,             // marketing name, e.g. Xiaomi Smart Band 10
    val bleNamePrefixes: List<String>,
    val pdType: Int?,             // catalog type; null if unknown, never guessed
    val transport: Transport,
    val tier: DeviceTier,
    val evidence: String?,        // issue/diagnostics reference for tested tiers
    val notes: String?,
)
```

Rules, adapted from OpenMemeBand's registry discipline:

- Unknown fields stay null/empty. Never guess a model code, prefix, or type.
- Identification precedence: exact model code from the account device list,
  then BLE advertised-name prefix, then unrecognised.
- Tier is evidence, not inference. Catalog family alone caps a device at
  EXPECTED. TESTED/COMMUNITY_TESTED require the evidence field.
- Capability answers from the device (auth-confirm bitmasks) are hints:
  a clear bit means absent, a set bit is not proof. Remember per-device
  answers locally instead of trusting the bitmask blindly.

## Where the data comes from

- A checked-in generated file, `DeviceCatalog.kt` (or JSON resource),
  produced by `tools/update-device-catalog.py`: anonymous fetch of
  `get_config_info_by_category` for all six regions, merged by model code,
  mapped to profiles with tier derived from family (pd_type + priv_uuid).
- Hand-curated overrides in a small separate file for tiers/evidence/notes
  (Band 10 TESTED, Watch 5 NOT_SUPPORTED_YET, and so on). The generator
  never overwrites overrides; it fails loudly if an override names a model
  that left the catalog.
- No runtime catalog fetch in the app: offline-first, no extra network
  surface, no dependency on an undocumented endpoint at runtime. Refresh is
  a maintainer action (or a weekly CI job opening a PR, like ha_miband).
- The static app `auth_key` cookie the endpoint expects already exists in
  miclient as a constant; the tool reads it from one place, never prints it.

## How the app uses it

- Device list: show tier badge next to each account device; NOT_SUPPORTED
  devices are listed with the reason instead of a Connect button that fails.
- Connect flow: transport decides the GATT service (FE95 today;
  PRIVATE_UUID is the extension point, with UUIDs taken from the catalog
  entry when implemented).
- Diagnostics: include model code, tier, transport, and identification
  method, so a community report carries exactly what promotion needs.
- Unknown model: still attempt FE95 connect (today's behavior), labelled
  unrecognised in diagnostics. The registry informs, it does not gate,
  except for known NOT_SUPPORTED families where failing fast is kinder.

## Open questions

1. Auth generation per family (MiWear V1 bond-and-verify vs V2 nonce):
   catalog does not say. MIGHT_WORK rows stay until researched or tested.
2. Activity-file format versions per generation: parser gates already warn
   on unknown versions; registry could record proven file versions per model
   as reports arrive.
3. Whether to publish the table in README now (direct Bluetooth unreleased)
   or keep it in docs/ until the feature ships. Recommendation: docs/ first,
   README section when direct Bluetooth is in a release.


## Auth and file formats

Auth generation is not per-model. The official app reads a 3-byte protocol
version from characteristic FE95/0050 at connect time: nonzero means V2
nonce auth, absent/zero means V1 bond-and-verify. The V1-auth population is
the private-UUID/cleartext legacy class (Band 4C, Mi Watch Lite/Color),
already Not supported yet above. Every family in Expected/Might work with
evidence uses the same V2 nonce handshake this app implements.

The real split is transport framing: BLE V1 (0051-0053, AES-CCM) vs BLE V2
(005E/005F, AES-CTR), same handshake and activity files. Current branch
implements BLE V2 only, so BLE V1 families moved to Not supported yet until
that framing is implemented; it is one transport addition, not per-device
work. Registry should record transport (BLE_V1/BLE_V2/private-UUID/cleartext)
probed from GATT characteristics at connect time, plus the FE95/0050 version
value in diagnostics. No authGeneration guesswork field.

Activity files are versioned per kind, not per device, and versions are
additive. Current parser gates vs Xiaomi supported range: daily details
v1-4 accepted (v5 exists), daily summary v3-5 (v6-7 exist), sleep details
v1-6 (full), sleep stages v2 only, manual v1-2 (v3 exists), workout summary
8 sport subtypes at exact versions, workout details/GPS/HRR not parsed.
Band 10 measured: details v4, summary v5. Newer devices (Band 11, Watch S5,
Redmi Watch 6) are the at-risk group if they emit details v5 or summary
v6-7: clean rejection, zero records. Extending those three gates following
the additive pattern covers Xiaomi's full current range for parsed kinds.
Diagnostics must report rejected file version and accepted range; today the
warning code omits the version.


## Private UUID and pairing confirmation

Private-UUID legacy (Band 4C/Redmi Band, Mi Watch Lite/Redmi Watch 1,
Mi Watch Color/Revolve): one transport project, three UUID families from
the catalog, cleartext protobuf, auth is bond plus subtype-5 verify carrying
the numeric account ID string. The server encrypt_key is not used. Activity
files are the same kinds/versions family, likely older versions (daily
summary v1-2, sleep stages v1) that current parser gates reject. The same
SAR framing component serves FE95 BLE V1 (Band 8 class, AES-CCM variant) and
private-UUID cleartext. Scope estimate 1-2 person-weeks together with BLE V1
framing, excluding hardware debugging. Tier stays Not supported yet until
implemented and proven on at least one device per family. Account ID is sent
in clear by protocol design; never log it.

Pairing confirmation is first-bind only. Official bind sequence is subtypes
17 getBindInfo, 18 verify, 19 confirmOOB, 25 bind result; reconnect with an
existing key is 26/27 only, no confirmation. There is no auth subtype 16 in
the official app; field 16 is the PSK response inside subtype 19. Code
compare (Band 10 Pro/11, Redmi Watch 5, Watch S3/S4) happens at Mi Fitness
first bind and does not block third-party reconnect with key plus existing
OS bond. First bind without Mi Fitness: local ECDH mode is feasible
client-side, but wearables use PSK mode, which needs Xiaomi server bind
endpoints and a logged-in account; that is a server project, not BLE.
Xiaomi Watch 5 is Wear OS over SPP with an extra Device ID credential;
Not supported for this app.
