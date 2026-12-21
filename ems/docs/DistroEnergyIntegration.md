## Distro Energy Integration

### What is Distro Energy?

[Distro Energy](https://developers.distro.energy) trades on the day-ahead electricity market on behalf of its
participants. Within Distro each participant is a **portfolio**. A portfolio submits day-ahead orders (volumes per
15-minute interval, optionally with a price range) and Distro places them on the market.

OpenRemote uses two Distro APIs, each optional and independent of the other:

- **Day-Ahead Order Submissions** submits the net power forecast of an EMS site as day-ahead market orders (this
  section)
- **GOPACS Connector** places redispatch orders in response to GOPACS congestion announcements (see
  [GOPACS Orders](#gopacs-orders))

The day-ahead API rules that shape the integration:

- Orders may be submitted up to five days in advance
- A new submission replaces any earlier submission for the same delivery day
- For next-day delivery Distro uses the most recent submission received before **09:00 Europe/Amsterdam** on the
  preceding day

### Credentials per Asset

Each `Ems Distro Energy Asset` carries its own Distro credentials, so every realm on a manager brings its own Distro
client. Distro assigns a portfolio to each client and refuses orders for any other, which keeps a realm out of another
customer's portfolio. A handler does not start while a credential it needs is blank.

The UI shows the credentials in plain text, and the API returns them, to every unrestricted user in the realm who may
read the asset. Restricted users never receive them, not even for assets linked to them, because the credential
attributes lack `accessRestrictedRead`. Make every user who may not see the credentials a restricted user.

### Getting Started

To submit day-ahead orders through OpenRemote, you need the following:

1. **Portfolio identifier** — The day-ahead portfolio agreed with Distro: the portfolio followed by the subportfolio,
   e.g. `slimstrandnet_telemetry_ami`. GOPACS orders use the portfolio alone, see [GOPACS Orders](#gopacs-orders)
2. **Client key** — The API key for the Distro API, sent as the `x-client-key` header. It goes on the asset as
   `clientKey`
3. **Net power forecast** — An `Ems Energy Optimisation Asset` whose `powerNet` attribute has predicted data points
   for the coming days. These predicted values are what gets submitted

#### Configuration

The following optional environment variables apply to every Distro asset on the manager:

| Variable                         | Required | Description                                                                                                      |
| -------------------------------- | -------- | ---------------------------------------------------------------------------------------------------------------- |
| `DISTRO_ENERGY_BASE_URL`         | No       | Base URL of the Distro API (default: `https://ibt.prod.distro.energy/api/v1`)                                    |
| `DISTRO_ENERGY_TIMEZONE`         | No       | Market time zone, used for delivery days, ISP positions and the 09:00 gate closure (default: `Europe/Amsterdam`) |
| `DISTRO_ENERGY_REQUEST_INTERVAL` | No       | Minutes between submission runs (default: `60`)                                                                  |

#### Asset Setup

In OpenRemote, create an `Ems Distro Energy Asset` as a child of an `Ems Energy Optimisation Asset` and set the
`portfolio` attribute to your Distro day-ahead portfolio, including the subportfolio, and `clientKey` to its client key.
The parent's `powerNet` forecast is submitted for this portfolio.

| Attribute        | Value Type       | Read-only | Purpose                                                                                                                     |
| ---------------- | ---------------- | --------- | --------------------------------------------------------------------------------------------------------------------------- |
| `portfolio`      | Text             |           | Distro day-ahead portfolio, e.g. `slimstrandnet_telemetry_ami`. Setting or changing it (re)starts the handler.              |
| `clientKey`      | Text (secret)    |           | Client key for the day-ahead API, sent as the `x-client-key` header. Setting or changing it (re)starts the handler.         |
| `lastSubmission` | Timestamp        | ✓         | When the last run that submitted at least one delivery day finished.                                                        |
| `daysSubmitted`  | Positive integer | ✓         | Number of delivery days submitted by the last run, which in practice is the forecast horizon in days. Written on every run. |

A run that finds no forecast at all sets `daysSubmitted` to `0` and leaves `lastSubmission` untouched, so a stalled
forecast shows up as a fresh `0` next to an old `lastSubmission`.

### Developer Guide

#### Components

```
distroenergy/
  DistroEnergyHandler.java        Schedules the submission runs, reads the powerNet forecast,
                                  builds the payload and posts it per delivery day
  DayAheadResource.java           RESTEasy client proxy for POST /trader/{portfolio}/day-ahead/data
  dto/DayAheadSubmission.java     DTO for one delivery day (data, day, creationTimestamp)
  dto/SubmissionData.java         DTO for one ISP entry (position, priceLow, priceHigh, volume)
```

`EmsOptimisationService` owns the handler lifecycle. It starts a handler at boot for every `Ems Distro Energy Asset`
with a `portfolio`, restarts it when its parent, `portfolio` or `clientKey` changes, and stops it when the asset is
deleted.
Handlers are keyed by asset id, so editing the portfolio replaces the handler instead of leaving the old one running.

A handler is not deployed, and a warning is logged, when:

- `portfolio` is blank
- the asset has no parent, or the parent is not an `Ems Energy Optimisation Asset`
- `clientKey` is blank
- the client cannot be created

These failures only affect that asset. The rest of the EMS service keeps running.

#### Data Flow

```mermaid
sequenceDiagram
    participant OR as OpenRemote (EMS)
    participant DB as Predicted datapoints
    participant API as Distro Day-Ahead API

    loop Every DISTRO_ENERGY_REQUEST_INTERVAL minutes (first run on the next :30)
        Note right of OR: Delivery days: tomorrow (before 09:00)<br/>or the day after (from 09:00) up to today + 5

        loop Per delivery day, until the first day without a forecast
            OR->>DB: Query parent powerNet (15-min AVG)
            DB-->>OR: Predicted datapoints
            Note right of OR: Build one entry per ISP<br/>(92, 96 or 100), fill gaps
            OR->>API: POST /trader/{portfolio}/day-ahead/data
            API-->>OR: 200 OK
        end

        OR->>OR: Update daysSubmitted and lastSubmission
    end
```

#### Schedule

The first run starts at the next half hour after deploy, then repeats every `DISTRO_ENERGY_REQUEST_INTERVAL` minutes. Each run submits
the delivery days from the first open day up to five days after today, market time:

- Before 09:00 the first open day is tomorrow
- From 09:00 tomorrow is closed, and the first open day is the day after tomorrow

The run stops at the first day without any forecast, since the days after it are beyond the forecast horizon too. There
is no catch-up state: because Distro replaces a day on every submission, the next run simply sends the latest forecast
again. With the default interval the 08:30 run is the last one that reaches tomorrow.

#### Payload

One request is sent per delivery day:

```json
{
  "day": 20260602,
  "creationTimestamp": 1780300800,
  "data": [
    { "position": 1, "volume": -10.5 },
    { "position": 2, "volume": -9.75 }
  ]
}
```

| Field                   | Source                                                                                                                  |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `day`                   | Delivery day in `YYYYMMDD` format, in market time                                                                       |
| `creationTimestamp`     | Current time in Unix seconds                                                                                            |
| `position`              | ISP number within the day, starting at `1` for 00:00–00:15. A day has 96 positions, 92 on the switch to DST, 100 off it |
| `volume`                | Average forecast `powerNet` over the ISP converted to kWh: `-powerNet × 0.25`, rounded to 0.01 kWh                      |
| `priceLow`, `priceHigh` | Not sent, so Distro submits market orders                                                                               |

Distro signs buys negative and sells positive. Positive `powerNet` is import, so a forecast of 42 kW import over an ISP
becomes a volume of `-10.5` kWh.

#### Gap Handling

Distro requires every position of the day to carry a volume, so gaps in the forecast are filled before submitting:

- **No forecast for the whole day** — The day is not submitted. Sending it would post a zero trading position for a day
  without a forecast
- **Gaps inside the forecast** — Submitted as `0.0` and logged as a warning, because `0.0` is a real trading position
- **Gaps after the forecast ends** — Submitted as `0.0` up to midnight, logged at fine level. This is expected when the
  forecast horizon ends partway through a day
- **Repeated hour on the switch off DST** — A forecast producer that writes a fixed 96-slot day has no values for the
  four extra ISPs. They reuse the next forecast value of the day instead of trading the hour away, and a warning is
  logged

#### Resilience

- A failure for one delivery day (HTTP error or exception) is logged as `Failed to submit day-ahead forecast for
portfolio … and day …` and the run continues with the next day. The schedule itself keeps running
- Stopping the handler cancels the schedule, interrupts any request in flight and closes the HTTP client
- Use `daysSubmitted` and `lastSubmission` to spot a stalled integration without reading the logs

### GOPACS Orders

Distro relays orders placed through its GOPACS Connector API to ETPA, where GOPACS can match them to solve grid
congestion. OpenRemote does not poll GOPACS for this: the announcement comes from an `Ems GOPACS Asset` with
redispatch enabled (see [GOPACS Integration](GopacsIntegration.md)), and `EmsOptimisationService` copies it to the
Distro asset next to it. Neither handler references the other. Orders are placed under the Distro asset's
`gopacsPortfolio`. That is the Distro portfolio alone, e.g. `slimstrandnet`, as Distro identifies the entities within it
by EAN. Day-ahead submissions use `portfolio`, which adds the subportfolio.

#### Configuration

| Variable                  | Required | Description                                                                                                                           |
| ------------------------- | -------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| `DISTRO_GOPACS_URL`       | No       | Base URL of the API (default: `https://api.distro.energy/v1`, development: `https://api.dev.distro.energy/v1`)                        |
| `DISTRO_GOPACS_TOKEN_URL` | No       | OAuth token endpoint (default: `https://auth.distro.energy/oauth2/token`, development: `https://auth.dev.distro.energy/oauth2/token`) |

Both variables are optional and apply to every Distro asset on the manager. The OAuth client comes from the asset, see
below. The handler does not start without a `gopacsPortfolio`, `gopacsClientId` and `gopacsClientSecret` on the asset.
Distro must also whitelist the manager's outbound IP address. Tokens are requested with client credentials and scope
`distro-api/gopacs.access`, cached and refreshed shortly before they expire.

#### Asset Setup

1. Place the `Ems Distro Energy Asset` under the same `Ems Energy Optimisation Asset` as the `Ems GOPACS Asset`. The
   announcement is copied from that GOPACS asset, and quantities are pre-filled from that parent's batteries
2. Set `gopacsPortfolio` to the Distro portfolio, e.g. `slimstrandnet`, `gopacsClientId` and `gopacsClientSecret` to
   the OAuth client Distro provided for it, and `gopacsEnabled` to `true` on the `Ems Distro Energy Asset`

These attributes are copied from the `Ems GOPACS Asset`:

| `Ems GOPACS Asset` attribute | Copied to `Ems Distro Energy Asset` attribute |
| ---------------------------- | --------------------------------------------- |
| `contractedEAN`              | `gopacsEan`                                   |
| `redispatchAnnouncementId`   | `gopacsAnnouncementId`                        |
| `redispatchStartTime`        | `gopacsStartTime`                             |
| `redispatchEndTime`          | `gopacsEndTime`                               |
| `redispatchBidValidityEnd`   | `gopacsBidValidityEnd`                        |
| `redispatchEanEffectivity`   | `gopacsEanEffectivity`                        |

They are copied when one of them changes on the GOPACS asset, when either asset is saved, and when the manager starts.
Only values that differ are written, so the redispatch poller rewriting the same announcement on each poll leaves the
Distro asset alone. Nothing is copied while the parent has more than one `Ems GOPACS Asset`. Remove attribute links set
up for an earlier version: they rewrite unchanged values, which makes the handler redo the pre-filled order on its next
start and drop what the operator entered.

| Attribute                            | Value Type       | Read-only | Purpose                                                                                          |
| ------------------------------------ | ---------------- | --------- | ------------------------------------------------------------------------------------------------ |
| `gopacsEnabled`                      | Boolean          |           | Starts or stops the GOPACS order handler. Stopping cancels the open orders                       |
| `gopacsPortfolio`                    | Text             |           | Distro portfolio the orders are placed under, without the subportfolio                           |
| `gopacsClientId`                     | Text             |           | OAuth client ID provided by Distro                                                               |
| `gopacsClientSecret`                 | Text (secret)    |           | OAuth client secret provided by Distro                                                           |
| `gopacsEan` … `gopacsEanEffectivity` | Copied           | ✓         | Announcement inputs, see the table above                                                         |
| `gopacsOrderType`                    | Enum             |           | `BUY` or `SELL` (dropdown). Pre-filled from the announcement, may be overridden                  |
| `gopacsOrderQuantity`                | Number (kW)      |           | Constant power over the whole window. Pre-filled from the batteries, may be overridden           |
| `gopacsOrderPrice`                   | Number (EUR/MWh) |           | Set by the operator, 0 or more. Changing it replaces the open orders of the current announcement |
| `gopacsConfirmOrder`                 | Boolean          |           | Set to `true` to place the order; reset by the handler                                           |
| `gopacsCancelOrders`                 | Boolean          |           | Set to `true` to cancel every open order; reset by the handler                                   |
| `gopacsOrders`                       | JSON object      | ✓         | Orders still being tracked, by reference, as last returned by Distro                             |
| `gopacsOrderHistory`                 | JSON object      | ✓         | One data point per order action, status change, refused confirmation or price change             |
| `gopacsSettlementHistory`            | JSON object      | ✓         | One data point per order with trades, holding all of them                                        |
| `gopacsLastSync`                     | Timestamp        | ✓         | When the tracked orders were last refreshed                                                      |

Changing `gopacsClientId` or `gopacsClientSecret` restarts the handler with the new client and keeps the tracked orders,
so a rotated secret does not cancel anything. A cancel that failed with the old secret is retried with the new one.
Clearing either one stops the handler and cancels the open orders, like setting `gopacsEnabled` to `false`.

#### Upgrading Existing Installations

Before per-asset credentials, every Distro asset used the `DISTRO_ENERGY_CLIENT_KEY`, `DISTRO_GOPACS_CLIENT_ID` and
`DISTRO_GOPACS_CLIENT_SECRET` environment variables. The manager no longer reads them. The migration
`V20261216_1530__AddCredentialAttributes.sql` adds `clientKey`, `gopacsClientId` and `gopacsClientSecret` to every
existing asset, empty, because SQL cannot read the environment. Until an operator fills them in, the day-ahead and
GOPACS order handlers of that asset do not start and log a warning naming the missing attributes. Open GOPACS orders
stay at Distro in the meantime and are picked up again once the handler starts. To upgrade a manager:

1. Collect the client key and the GOPACS Connector client of each realm from Distro. Realms that served the same
   customer through the shared variables take the same values.
2. Deploy after the 09:00 gate closure, so the gap closes long before the next one. Submissions reach five days ahead.
3. Enter the credentials on each `Ems Distro Energy Asset`. Edit mode of the asset viewer lists every attribute, so this
   works before the viewer config has the new panel entries.
4. Check that `daysSubmitted` and `lastSubmission` update after the next run at half past the hour. For assets with
   `gopacsEnabled`, check the manager log for `Deployed Distro GOPACS handler for asset …` once the credentials are
   saved, and for no `Failed to list the Distro GOPACS orders for asset …` after the first poll five minutes later.
   `gopacsLastSync` only updates while the asset tracks orders, so it does not show whether the credentials work.
5. Remove the obsolete environment variables from the deployment.

An `Ems Distro Energy Asset` created before GOPACS orders has none of the `gopacs*` attributes, and updating the
extension does not add them on its own. The migration `V20261111_01__AddDistroGopacsOrderAttributes.sql` runs when the
manager starts and adds every missing one, with the value type and read-only and data point meta in the table above.
Attributes an asset already has keep their value and meta. `gopacsEnabled` is added empty, so no orders are placed
until an operator sets it to `true`. On the same start the announcement inputs are copied from the `Ems GOPACS Asset`
next to it.

GOPACS orders used to be placed under `portfolio`. The migration `V20261208_0930__AddDistroGopacsPortfolioAttribute.sql`
adds `gopacsPortfolio` with the value of `portfolio`, so the order handler keeps its portfolio across the upgrade. If
`portfolio` held the GOPACS portfolio, set it to the day-ahead portfolio afterwards.

The asset viewer panels for the new attributes come from `ems/config/asset-types.json`, which is only written into the
manager config when an energy management system is created. To show them in an existing installation, either:

- Set `createEnergyManagementSystem` to `true` on the `Ems Energy Optimisation Setup Asset`. It writes the viewer config
  before checking the name, so with the name of an existing system it creates no assets. This replaces the viewer
  config of every EMS asset type with the one shipped in the extension, so redo any changes made to it.
- Or copy the `EmsDistroEnergyAsset` entry of `asset-types.json` into `pages.assets.viewer.assetTypes` of the manager
  config by hand.

#### Workflow

```mermaid
sequenceDiagram
    participant G as Ems GOPACS Asset
    participant D as Ems Distro Energy Asset
    actor Op as Operator
    participant API as Distro GOPACS API

    G->>D: copied by EmsOptimisationService (announcement, window, effectivity)
    D->>D: Pre-fill gopacsOrderType and gopacsOrderQuantity
    Op->>D: Set gopacsOrderPrice, toggle gopacsConfirmOrder
    D->>API: POST /gopacs/{portfolio}/orders
    loop Every 5 minutes while orders are tracked
        D->>API: GET /gopacs/{portfolio}/orders/{reference}
        D->>API: GET /settlements/gopacs/{portfolio}/{reference} (once final)
    end
    Op->>D: Change gopacsOrderPrice
    D->>API: PUT /gopacs/{portfolio}/orders/{reference}
    Op->>D: Toggle gopacsCancelOrders
    D->>API: DELETE /gopacs/{portfolio}/orders/{reference}
```

#### Order Sizing

**Order type** comes from the GOPACS EAN effectivity category, `BUY_<effectivity>_SELL_<effectivity>`, ranked
`NONE` < `VERY_LOW` < `LOW` < `MODERATE` < `HIGH` < `VERY_HIGH` < `MAXIMUM`. The more effective side wins.
`BUY_NONE_SELL_NONE` suggests nothing. On `BUY_MODERATE_SELL_MODERATE` the side the batteries can offer more of wins,
`BUY` on a draw. `BUY` means consume more (charge) and `SELL` means consume less (discharge).

**Quantity** is the constant power the batteries under the parent optimization asset can hold for the whole window:

- Only batteries allowed to charge (`BUY`) or discharge (`SELL`) and not `disconnected` count
- Per battery, the lower of its power and its energy over the window:
  - Power: `chargePowerMaximum` (`BUY`) or `dischargePowerMaximum` (`SELL`)
  - Energy: the headroom to `energyLevelPercentageMaximum` (`BUY`, divided by `chargeEfficiency`) or to
    `energyLevelPercentageMinimum` (`SELL`, multiplied by `dischargeEfficiency`), divided by the window duration
- The sum over the batteries, rounded down to 100 kW steps. Distro's minimum order is 0.1 MW

One battery's spare energy cannot cover another's power, so the limit is taken per battery before adding up. The handler
pre-fills type and quantity whenever the announcement, its window or its effectivity changes, overwriting what was
there. When it starts, it does the same if any of those changed after type and quantity were last written, as happens
when they are copied in while it is not running. A type or quantity entered after the last change is kept.

#### Placing an Order

On `gopacsConfirmOrder` the handler rounds the quantity down to 100 kW steps and the price to cents, as Distro takes at
most one decimal in MW and two in EUR/MWh. It strips the `ean.` prefix GOPACS uses from the EAN. It then checks that
there is an announcement, an 18-digit EAN, a `BUY` or `SELL` type, a quantity of at least 100 kW, a price, and a
non-empty window that starts more than 15 minutes from now (Distro's latest expiry). When `gopacsBidValidityEnd` is
known it must not have passed, as GOPACS no longer takes bids for the announcement after it. A failed check is logged
and recorded as `REFUSED` in `gopacsOrderHistory`. The order is sent with:

| Field                  | Source                                                                                                                                    |
| ---------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| `reference`            | A new random UUID                                                                                                                         |
| `quantity`             | `gopacsOrderQuantity` in MW                                                                                                               |
| `start`, `end`         | `gopacsStartTime`, `gopacsEndTime` in Unix seconds                                                                                        |
| `metadata`             | `{"announcementId": <gopacsAnnouncementId>, "assetId": <asset id>}`, which links the order to its announcement and asset                  |
| `customExpirationTime` | `gopacsBidValidityEnd` rounded down to a quarter-hour, unless it is unknown, passed, or after Distro's default of 15 minutes before start |

The order is tracked as `PENDING` before it is posted. When Distro rejects it with a `4xx` it is untracked again. On a
timeout or a `5xx` it stays tracked, because Distro may have accepted it: the next poll picks up its real status, or
untracks it when Distro answers `404`. Either way the failure is recorded as `CREATE_FAILED` with the order's
reference and request, so it can be looked up with Distro. A rejected order is recorded without a status.

Saving the tracked orders on the asset is asynchronous, so a crash just after Distro accepted an order can leave it
untracked. The first poll after the handler starts therefore lists the `PENDING`, `SUBMITTED` and `LOCKED` orders of the
portfolio and tracks those whose `assetId` is the asset's but are not tracked yet, recording `ADOPTED` in
`gopacsOrderHistory`. If Distro cannot list them, the next poll tries again.

#### Order Lifecycle

`PENDING` and `SUBMITTED` orders are open. Distro holds a `LOCKED` order for matching, so it cannot be replaced or
canceled (Distro answers `423`).

A price change replaces the `SUBMITTED` orders of the current announcement at the price the asset holds when the
change is processed, so two quick changes cannot leave an order at the older price. Orders already at that price are
left alone. Every poll replaces again what it refreshed and finds at another price, so an order that was still
`PENDING` when the price changed, or whose replace failed, gets the new price once it is `SUBMITTED`. Orders the
operator asked to cancel keep their price.

Open orders are canceled when the operator sets `gopacsCancelOrders`. A failed cancel is retried after every poll that
refreshes the order, until the cancel succeeds or the order is no longer open, at the latest when it expires. Each
failed attempt is recorded as `CANCEL_FAILED` in `gopacsOrderHistory`. The request is kept in memory, so a manager
restart forgets it. A handler restarted for new credentials keeps it.

An order stays open when its announcement closes or another announcement is selected. It expires at the bid validity end
of its announcement, and the operator can cancel it earlier.

An order that ends `SETTLED`, `EXPIRED`, `REJECTED` or `CANCELED` has its trades fetched. A partly matched order stays
`SUBMITTED` at Distro and can end in any of these with trades, so all four are checked. All trades of an order are
recorded as one data point in `gopacsSettlementHistory`, with the capacity, volume and price units Distro reports
(`MW`/`MWH`/`EUR/MWH` or `KW`/`KWH`/`EUR/KWH`), after which the order is no longer tracked. An empty answer means no
trades, except for a `SETTLED` order, which always has some. A failed fetch, or a `SETTLED` order without trades, keeps
the order tracked and is retried on every poll until one day after the window ends. It is then recorded as
`SETTLEMENTS_FAILED` and dropped, as is a fetch Distro refuses with a `4xx` other than `401`. The tracked orders are
saved on the asset, so a restart picks them up again, retries included.

Setting `gopacsEnabled` to `false` or deleting the asset cancels every open order. A cancel that fails for a reason a
retry may fix is tried up to five times in all, 1, 2, 4 and 8 minutes apart. If any are still open after that, the
handler logs them at `SEVERE`: cancel them in Distro, as they can still be matched. `LOCKED` orders cannot be canceled
and stay at Distro. After a disable they are tracked again once the handler is re-enabled. After a delete nothing tracks
them any more and their trades are not recorded, so check for them in Distro before deleting an asset. Changing
`gopacsPortfolio` stops the handler in the same way and starts a new one under the new portfolio. Distro does not know the
remaining orders under that portfolio, so the new handler drops them on its first poll.

#### Components

```
distroenergy/
  DistroGopacsHandler.java        Pre-fills, places, replaces, cancels and polls orders for one asset
  DistroGopacsResource.java       RESTEasy client proxy for the GOPACS Connector API
  dto/GopacsOrderRequest.java     Create and replace body
  dto/GopacsOrder.java            Order as stored by Distro
  dto/GopacsOrderPage.java        One page of listed orders
  dto/GopacsSettlement.java       One trade of an order
```

### Testing

To test against Distro's development environment, set `DISTRO_ENERGY_BASE_URL` to
`https://ibt.dev.distro.energy/api/v1`. The Distro spec also defines a `GET /healthz` endpoint for checking that the API is reachable.

Automated tests:

- `DistroEnergyHandlerTest` — payload building, volume conversion, DST days and gap filling
- `DistroEnergyHandlerStatusTest` — status attributes written after a run and the gate closure boundary
- `DistroGopacsHandlerTest` — order type and quantity rules, expiration, and the create, replace, cancel and poll flows
- `DistroGopacsHandlerHttpTest` — OAuth token request, bearer reuse and the JSON wire format against WireMock
- `EmsOptimisationServiceDistroEnergyTest` — day-ahead and GOPACS handler lifecycle in `EmsOptimisationService`
