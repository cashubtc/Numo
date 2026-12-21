# NFC NDEF Cashu Payment Protocol – Payer (Reader) Specification

This document formalizes the **NFC/NDEF tap-to-pay protocol implemented in this repo** under
`app/src/main/java/com/electricdreams/numo/ndef/`.

It describes exactly what a **payer device** (NFC reader/writer) must do on the wire
(APDUs, payloads, chunking) to:

1. Read a **payment payload** (BIP-321 URI, Cashu payment request, or Lightning invoice) from a PoS terminal that emulates a **Type 4 NDEF tag**.
2. Write a **NUT-18 `PaymentRequestPayload`** JSON object back to the PoS to fulfill the payment request.

For backwards compatibility with older wallets, Numo also continues to accept **legacy naked Cashu tokens** (see Section 5.4 and Section 6.2.5), though new and updated payer implementations MUST respond with a NUT-18 `PaymentRequestPayload`.

All protocol details below correspond directly to the behavior implemented by:

- `NdefHostCardEmulationService`
- `NdefProcessor`
- `NdefApduHandler`
- `NdefUpdateBinaryHandler`
- `NdefStateManager`
- `NdefMessageBuilder`
- `NdefMessageParser`
- `NdefConstants`
- `CashuPaymentHelper`
- `PaymentRequestActivity`

---

## 1. Roles and High‑Level Flow

### 1.1 Roles

- **PoS terminal (this app)**
  - Runs `NdefHostCardEmulationService` (HCE) and emulates an **NFC Forum Type 4 NDEF tag**.
  - Exposes:
    - NDEF Tag Application AID: `D2 76 00 00 85 01 01`.
    - A **Capability Container (CC) file** (`E1 03`).
    - A **single NDEF file** (`E1 04`).
  - When a payment is active, the NDEF file contains a **payment payload** (a BIP-321 URI, a Cashu payment request, or a Lightning invoice) as a single NDEF **Text** record.
  - After the payer writes back an NDEF message, the PoS extracts a **NUT-18 `PaymentRequestPayload`** JSON object (falling back to legacy naked Cashu token extraction for backwards compatibility) and processes the payment.

- **Payer device**
  - Acts as **ISO‑DEP / NFC reader**.
  - Sends APDUs to the PoS tag.
  - Reads the payment request NDEF.
  - Writes an NDEF message containing a JSON-serialized **NUT-18 `PaymentRequestPayload`** (in an NDEF **Text** record or `application/json` **MIME Media** record).

### 1.2 High‑Level Message Flow

1. Payer establishes ISO‑DEP connection to the PoS HCE service.
2. Payer **selects the NDEF Tag Application** via ISO 7816 AID SELECT.
3. Payer may **select and read the CC file** to learn file IDs and (advertised) limits.
4. Payer **selects the NDEF file** and **reads** the NDEF message containing the payment payload.
5. Payer processes the payload off‑tag (extracting the Cashu `PaymentRequest` or Lightning invoice as needed) and prepares proofs covering the requested amount, unit, and mint constraints.
6. Payer **writes a new NDEF message** (Text record or `application/json` MIME record) containing a JSON-serialized **NUT-18 `PaymentRequestPayload`** via one or more UPDATE BINARY APDUs.
7. PoS parses the written NDEF, validates the `PaymentRequestPayload` (unit, amount, allowed mints), and redeems the proofs (or swaps them into the merchant's Lightning mint when unknown-mint swapping is enabled).

---

## 2. Application and Files Exposed by the PoS Tag

### 2.1 NDEF Tag Application AID

Defined in `NdefConstants.NDEF_SELECT_AID` and `NdefHostCardEmulationService.AID_SELECT_APDU`:

```text
00 A4 04 00 07 D2 76 00 00 85 01 01 00
```

- CLA = `00`
- INS = `A4` (SELECT)
- P1 = `04` (select by AID)
- P2 = `00`
- Lc = `07`
- Data = `D2 76 00 00 85 01 01`
- Le = `00`

**Tag behavior** (`NdefProcessor.processCommandApdu` and `NdefHostCardEmulationService.isAidSelectCommand`):

- If the command matches `NDEF_SELECT_AID` **byte for byte**, `NdefProcessor` returns `0x9000`.
- If it does not match exactly but the first 13 bytes match `AID_SELECT_APDU` in `NdefHostCardEmulationService`, the outer service still returns `0x9000`.
- No other internal state depends on this beyond allowing further APDUs.

### 2.2 Capability Container (CC) File

Defined in `NdefConstants.CC_FILE`:

```text
Offset  Value (hex)   Meaning
------  ------------  --------------------------------------
0x00    00 0F         CCLEN = 15 bytes
0x02    20            Mapping version 2.0
0x03    00 3B         MLe = 0x003B = 59 bytes (max READ)
0x05    00 34         MLc = 0x0034 = 52 bytes (max UPDATE)
0x07    04            T = NDEF File Control TLV
0x08    06            L = 6 (length of this TLV)
0x09    E1 04         NDEF File ID
0x0B    70 FF         Max NDEF size = 0x70FF (28,671 bytes)
0x0D    00            Read access (unrestricted)
0x0E    00            Write access (unrestricted)
```

The CC file is exposed under **File ID `E1 03`**.

### 2.3 NDEF File

The NDEF file is referenced in the CC file as **File ID `E1 04`** and is treated by
this implementation as a standard **Type 4 NDEF file**:

```text
Byte 0-1 : NLEN (big‑endian 16‑bit length of NDEF message, not including NLEN bytes)
Byte 2.. : NDEF message bytes (one or more NDEF records)
```

The PoS **only ever populates** this file from its own side when it wants to expose a
payment request. The payer can read it and later write a new NDEF message back.

---

## 3. APDU Commands Implemented by the PoS Tag

Implementation references:
- `NdefProcessor`
- `NdefApduHandler`
- `NdefUpdateBinaryHandler`
- `NdefConstants`

### 3.1 SELECT FILE (by File ID)

A SELECT FILE command is recognized when the first 4 bytes equal
`NdefConstants.NDEF_SELECT_FILE_HEADER = 00 A4 00 0C` and the APDU has at least 7
bytes (CLA, INS, P1, P2, Lc=2, FileID[2]).

**Command format:**

```text
00 A4 00 0C 02 XX YY
```

Where `XX YY` is the 2‑byte file ID.

**Tag behavior** (`NdefApduHandler.handleSelectFile`):

- If `XX YY == E1 03` (CC file ID):
  - `selectedFile = CC_FILE` (constant 15‑byte array from `NdefConstants`).
  - Response: `90 00`.

- If `XX YY == E1 04` (NDEF file ID):
  - If **and only if** both:
    - `stateManager.isInWriteMode() == true`, and
    - `stateManager.getMessageToSend()` is a non‑empty string

    then:

    - `ndefMessage = NdefMessageBuilder.createNdefMessage(messageToSend)` is built
      (see section 4.1).
    - `selectedFile = ndefMessage`.
    - Callback `onMessageSent()` is invoked.
    - Response: `90 00`.

  - Otherwise (no active payment request or write mode disabled):
    - Response: `6A 82` (file not found / unsupported in this mode).

- For any other file ID:
  - Response: `6A 82`.

### 3.2 READ BINARY

A READ BINARY command is recognized when the first two bytes equal
`NdefConstants.NDEF_READ_BINARY_HEADER = 00 B0` and the APDU has at least 5 bytes.

**Command format:**

```text
00 B0 P1 P2 Le
```

- `offset = (P1 << 8) | P2`.
- `length = Le` (0 is treated as 256).

**Tag behavior** (`NdefApduHandler.handleReadBinary`):

- If `selectedFile == null` or APDU length < 5 or `offset >= selectedFile.length`:
  - Response: `6A 82`.

- Else:
  - If `offset + length > selectedFile.length`, `length` is clamped to `selectedFile.length - offset`.
  - Return `selectedFile[offset .. offset+length-1]` followed by `90 00`.

**Important – enforcement of MLe:**

- The CC file advertises `MLe = 0x003B = 59` bytes.
- The implementation **does not enforce** this limit.
- Any `Le` in the range 1..255 (or 0 = 256) works as long as `offset < selectedFile.length`.

### 3.3 UPDATE BINARY

An UPDATE BINARY command is recognized when the first two bytes equal
`NdefConstants.NDEF_UPDATE_BINARY_HEADER = 00 D6` and the APDU has at least 5 bytes.

**Command format:**

```text
00 D6 P1 P2 Lc [data...]
```

- `offset = (P1 << 8) | P2`.
- `dataLength = Lc`.
- `data = apdu[5 .. 5+Lc-1]`.

**Tag behavior** (`NdefUpdateBinaryHandler.handleUpdateBinary`):

1. If `selectedFile == null` or APDU length < `5 + Lc`:
   - Response: `6A 82`.

2. If `selectedFile` equals the static `CC_FILE` array (byte‑wise compare):
   - Writing to CC is forbidden.
   - Response: `6A 82`.

3. The data is written into an internal **receive buffer**:
   `byte[] ndefData = stateManager.getNdefData()` (size = 65,536 bytes).

   - If `offset + Lc > ndefData.length`:
     - Response: `6A 82`.

   - Otherwise:
     - Copy `data` into `ndefData` at `offset`.
     - Update `lastMessageActivityTime`.

4. If `offset == 0 && Lc >= 2`, the first two bytes are treated as an NDEF
   **length header** (NLEN). In this case `handleLengthHeaderUpdate` is called
   (see 5.1.1).

5. Otherwise, `checkForCompleteMessage(offset, Lc)` is called to see whether a full
   NDEF message has been received (see 5.1.1).

6. The handler **always** returns `90 00` for a syntactically valid write that fits
   in the buffer, regardless of whether the NDEF message later validates or the
   Cashu payment succeeds. All application‑level errors are handled above the APDU layer.

**Enforcement of MLc:**

- The CC file advertises `MLc = 0x0034 = 52` bytes.
- The implementation **does not check MLc**.
- Any `Lc` value that keeps `offset + Lc` within the 65,536‑byte buffer is accepted.

---

## 4. Outgoing NDEF (Payment Request) from PoS to Payer

### 4.1 Structure of the NDEF Message

When `NdefHostCardEmulationService.setPaymentRequest(String paymentRequest, long amount)`
is called, the following happens:

- `stateManager.messageToSend = paymentRequest`.
- `stateManager.isInWriteMode = true`.
- `stateManager.processIncomingMessages = true`.

Later, when the payer sends `SELECT FILE E1 04`, the tag builds an NDEF message via
`NdefMessageBuilder.createNdefMessage(messageToSend)`.

`createNdefMessage(String message)` produces:

1. **Text payload**

   ```text
   languageCode = "en"    (ASCII)
   textBytes    = message  (UTF‑8)
   statusByte   = length(languageCode)  // 2 (UTF‑8 encoding implied by bit 7 = 0)

   payload = [ statusByte ][ 'e' ][ 'n' ][ textBytes... ]
   ```

2. **Record type**

   ```text
   type = "T" (ASCII 0x54)   // well‑known "Text" record
   ```

3. **Record header**

   - If `payload.length <= 255`, the **Short Record (SR)** form is used:

     ```text
     header[0] = 0xD1  // MB=1, ME=1, SR=1, TNF=1 (well‑known)
     header[1] = 0x01  // type length = 1
     header[2] = payload.length (1 byte)
     header[3] = 0x54  // 'T'
     header[4..] = payload bytes
     ```

   - If `payload.length > 255`, the **normal record** form is used:

     ```text
     header[0] = 0xC1  // MB=1, ME=1, SR=0, TNF=1 (well‑known)
     header[1] = 0x01  // type length = 1
     header[2..5] = payload length (4 bytes, big‑endian)
     header[6]     = 0x54  // 'T'
     header[7..]   = payload bytes
     ```

4. **Type 4 NDEF file framing**

   The full byte array returned by `createNdefMessage` is:

   ```text
   NLEN = recordHeader.length
   full[0] = (NLEN >> 8) & 0xFF
   full[1] = NLEN & 0xFF
   full[2..] = recordHeader
   ```

   This is exactly what is used as `selectedFile` for READ BINARY when the NDEF
   file is selected.

### 4.2 Semantic Content of `messageToSend`

`messageToSend` is the payload string. Its format depends on the active mode on the PoS device. It is always encoded as UTF-8 text inside an NDEF Text record. It will be one of the following formats:

1. **Unified (Default):** A BIP-321 URI containing the available payment methods, such as a NUT-26 Bech32m-encoded Cashu payment request (`CREQ=CREQB1...`, with `creqA...` fallback), a BOLT11 Lightning invoice (`LIGHTNING=LNBC...`), and optionally an Arkoor address (`AMOUNT=...&ARK=ARK1...`).
   Example: `BITCOIN:?LIGHTNING={lnbc_invoice}&CREQ={cashu_bech32}` (query parameter names and Bech32m values may be uppercase for QR density; decoders MUST handle them case-insensitively).
2. **Cashu:** A raw NUT-18 Cashu payment request.
   Format: `creqA...` (or `creqb1...`).
3. **Lightning:** A standard BOLT11 Lightning invoice.
   Format: `lnbc...`

From the payer’s point of view, the **payment request NDEF** is:

- A Type 4 NDEF file containing:
  - `NLEN` (2 bytes), followed by
  - A single **Text record** with:
    - language code `"en"`.
    - payload text equal to the ASCII/UTF‑8 encoded string of one of the above formats.

### 4.3 Mint List Semantics in Payment Requests

The encoded Cashu payment request string (whether represented as raw `creqA...` or NUT-26 Bech32m `creqb1...` within the BIP-321 URI) MAY contain a list of allowed mints (`m`) as part of its encoded payload. How this field is populated depends on the merchant’s settings in the Numo app:

- **Setting: “Accept payments from unknown mints” ENABLED**
  (internally: `MintManager.isSwapFromUnknownMintsEnabled() == true`)

  - The PoS **omits** the `m` (`mints`) field entirely from the `PaymentRequest`.
  - Rationale: some paying wallets interpret an explicit `mints` list as a **strict requirement**, not a hint. Omitting the field allows any wallet to pay with proofs from mints it chooses, including mints that are not yet configured on the merchant’s device.
  - Enforcement still happens on the PoS side:
    - The PoS checks that the received ecash covers the **expected amount** and **unit**.
    - If the payment's mint is not in the merchant’s configured list, and the swap feature is enabled, the PoS will attempt to **swap** the incoming ecash into the merchant’s configured Lightning mint.

- **Setting: “Accept payments from unknown mints” DISABLED**
  (`MintManager.isSwapFromUnknownMintsEnabled() == false`)

  - The PoS **includes** the configured **allowed mints** in the `PaymentRequest.m` field.
  - From the paying wallet’s perspective this is treated as a strict allow‑list: only these mints should be used when constructing the payment.

This behavior applies uniformly to:

- NDEF/HCE payment requests created via `CashuPaymentHelper.createPaymentRequest(…)` (used by `PaymentMethodHandler` and `PaymentRequestActivity`).
- Nostr‑transport payment requests created via `CashuPaymentHelper.createPaymentRequestWithNostr(…)` (used by `NostrPaymentHandler`).

In all cases, **omitting** the mints field does *not* weaken the PoS’s validation logic; it only relaxes the constraint given to the paying wallet about which mints it may use.

---

## 5. Incoming NDEF (`PaymentRequestPayload` & Legacy Tokens) from Payer to PoS

Incoming NDEF messages are handled by:

- `NdefUpdateBinaryHandler` (for aggregation and framing).
- `NdefMessageParser` (for parsing NDEF records).
- `NdefHostCardEmulationService`, `CashuPaymentHelper`, and `PaymentRequestActivity` (for Cashu‑specific extraction, validation, and redemption).

### 5.1 Receive Buffer and Framing

- All UPDATE BINARY data bytes are written into a single buffer:

  ```java
  byte[] ndefData = new byte[NdefConstants.MAX_NDEF_DATA_SIZE]; // 65536
  ```

- The **first two bytes** (`ndefData[0]`, `ndefData[1]`) are interpreted as
  `NLEN` – the length of the NDEF message **excluding** the NLEN bytes.

- The **expected NDEF length** is stored as `expectedNdefLength` in
  `NdefStateManager`.

#### 5.1.1 How a Complete Message is Detected

A complete NDEF message is considered received and scheduled for processing when
any of the following conditions are met (all derived from
`NdefUpdateBinaryHandler.handleLengthHeaderUpdate` + `checkForCompleteMessage`):

1. **Header + full body present in a single UPDATE**:

   - `offset == 0`, `Lc >= 2`,
   - `newLength = ((ndefData[0] & 0xFF) << 8) | (ndefData[1] & 0xFF)` is `> 0`,
   - and `offset + Lc >= newLength + 2` (i.e. this single UPDATE covers the entire `NLEN + body`).
   - Result: `processMessageAndReset(ndefData)` is called.

2. **Final 2‑byte NLEN header written after body is already present (Pattern B)**:

   - `offset == 0`, `Lc == 2`,
   - `newLength > 0`,
   - `hasNonZeroData(ndefData, newLength)` returns true (any non‑zero byte between indices `2` and `min(newLength + 1, ndefData.length - 1)`).
   - Result: `processMessageAndReset(ndefData)` is called.

3. **Body written after header (or after NLEN + first chunk), using multiple UPDATEs (Patterns A & C)**:

   - `expectedNdefLength > 0` has already been set by a previous header write (`offset == 0`, `Lc >= 2`).
   - A later UPDATE BINARY call satisfies `(offset + Lc) >= expectedNdefLength + 2`.
   - Result: `processMessageAndReset(ndefData)` is called.

4. **Timeout on partial message with data present**:

   - `expectedNdefLength > 0`,
   - `hasNonZeroData(ndefData, expectedNdefLength)` returns true,
   - No UPDATE BINARY is received for longer than `MESSAGE_TIMEOUT_MS = 3000 ms`.
   - Result: timeout path in `handlePartialMessage` calls `processMessageAndReset(ndefData)`.

If `newLength == 0` when header is written, this is treated as initialization;
`expectedNdefLength` is set to 0 and no message is processed at that point.

#### 5.1.2 Effect of `processMessageAndReset`

When a complete message is detected:

1. A slice of `ndefData` is copied:

   - If `expectedNdefLength > 0` and `expectedNdefLength + 2 <= ndefData.length`,
     `copyLength = expectedNdefLength + 2`.
   - Else, `copyLength = ndefData.length`.
   - `ndefCopy = Arrays.copyOf(ndefData, copyLength)`.

2. `shouldProcess = stateManager.isProcessIncomingMessages()` is read.

3. A **background thread** is spawned that runs:

   ```java
   messageParser.processReceivedNdefMessage(ndefCopy, shouldProcess);
   stateManager.resetForNextMessage(); // resets length + buffer + timestamps
   ```

4. `handleUpdateBinary` **immediately** returns `0x9000` to the payer,
   regardless of success/failure in the background logic.

### 5.2 NDEF Parsing Rules (Incoming Messages)

Parsing is implemented in `NdefMessageParser`.

1. **Initial framing (Type 4 header):**

   - `processReceivedNdefMessage(byte[] ndefData, boolean processIncomingMessages)`:

     - If `processIncomingMessages == false`: the message is ignored.
     - Otherwise:
       - If `ndefData.length < 2`: invalid, ignored.
       - `totalLength = ((ndefData[0] & 0xFF) << 8) | (ndefData[1] & 0xFF)`.
       - If `totalLength <= 0`: invalid, ignored.
       - If `totalLength + 2 > ndefData.length`: invalid/incomplete, ignored.
       - `offset = 2`; `parseNdefRecord(ndefData, offset)` is called.

2. **Record parsing (`parseNdefRecord`)**:

   - Reads one **single NDEF record** starting at `offset`.
   - Header byte: `header = ndefData[offset]`.
   - `typeLength = ndefData[offset + 1] & 0xFF`; must be `> 0`.
   - SR flag: `isShortRecord = (header & 0x10) != 0`.
   - IL flag: `hasIdLength = (header & 0x08) != 0`.
   - TNF: `tnf = header & 0x07`.

   - If `isShortRecord`:
     - `payloadLength = ndefData[offset + 2] & 0xFF` (1 byte, max 255).
     - `cursor = offset + 3`.

   - Else (normal record — **required when payload > 255 bytes**, which is typical for JSON `PaymentRequestPayload` messages):
     - `payloadLength` is 4‑byte big‑endian at `offset + 2 .. offset + 5`.
     - `cursor = offset + 6`.

   - If `hasIdLength`:
     - `idLength = ndefData[cursor] & 0xFF`; `cursor++`.
   - Else:
     - `idLength = 0`.

   - `typeFieldStart = cursor`.
   - `payloadLength` must be `> 0`.
   - `typeField = ndefData[typeFieldStart .. typeFieldStart + typeLength - 1]` (ASCII).
   - `payloadStart = typeFieldStart + typeLength + idLength`.

   - Accepted record types:

     | Record Type | TNF | Type Field | Purpose |
     | --- | --- | --- | --- |
     | **Text** | `0x01` (Well-Known) | `"T"` (`0x54`) | **NUT-18 `PaymentRequestPayload` JSON** (also accepts legacy naked tokens / token URLs) |
     | **JSON MIME** | `0x02` (MIME Media) | `"application/json"` (case-insensitive, optional parameters like `; charset=utf-8` ignored) | **NUT-18 `PaymentRequestPayload` JSON** |
     | **URI** *(legacy)* | `0x01` (Well-Known) | `"U"` (`0x55`) | Legacy naked token URLs |
     | **Binary Cashu MIME** *(legacy)* | `0x02` (MIME Media) | `"application/octet-stream"` (case-insensitive) | Legacy binary-encoded Cashu tokens (`Token.fromRawBytes`) |

   - If none of these match, the message is logged and ignored, and no callback is invoked.

3. **Text record decoding (`parseTextRecord`)**:

   - First payload byte is the **status** byte:
     - Bit 7 (`0x80`): `0` = UTF-8, `1` = UTF-16.
     - Lower 6 bits (`0x3F`): `languageCodeLength`.
   - `textStart = payloadStart + 1 + languageCodeLength`.
   - `textLength = payloadLength - 1 - languageCodeLength`.
   - Decodes `ndefData[textStart .. textStart + textLength - 1]` using UTF-8 (or UTF-16 if bit 7 is set) and invokes `callback.onNdefMessageReceived(text)`.

4. **JSON MIME record decoding (`parseJsonMimeRecord`)**:

   - Decodes `ndefData[payloadStart .. payloadStart + payloadLength - 1]` directly as UTF-8 JSON and invokes `callback.onNdefMessageReceived(jsonText)`.

5. **URI record decoding (`parseUriRecord`, legacy)**:

   - First payload byte is `uriIdentifierCode` (0x00–0x23 mapped to prefixes via `NdefUriProcessor.getUriPrefix`).
   - Prepends prefix to the remaining UTF-8 bytes and invokes `callback.onNdefMessageReceived(fullUri)`.

6. **Binary Cashu MIME record decoding (`parseCashuBinaryTokenRecord`, legacy)**:

   - Decodes raw payload bytes via `org.cashudevkit.Token.fromRawBytes(payloadBytes)` and re-encodes via `encode()` (e.g. `crawB...`), invoking `callback.onNdefMessageReceived(encodedToken)`.

### 5.3 NUT-18 `PaymentRequestPayload` Extraction & Validation (Primary Format)

Per [NUT-18](https://github.com/cashubtc/nuts/blob/main/18.md) (including [cashubtc/nuts#506](https://github.com/cashubtc/nuts/pull/506)), a payer fulfilling a Cashu `PaymentRequest` MUST respond with a JSON-serialized **`PaymentRequestPayload`** object carrying the optional payment `id` and a NUT-00 serialized `token`:

```json
{
  "id": "a1b2c3d4",
  "token": "cashuBo2FtcWh0dHBzOi8vbWludC50ZXN0YXVjc2F0YXSBomFpSAIlRqsKLe6fYXCBpGFhCGFzeEIwMjQwYzE4NmYzZTE5ZjZmOGNkMDBkYjgxYzUyNjZkNWM3NGRkY2E0OGZmODQ4ZWZkMGUzZTEyNWIyODQ2ZjMwZDlhY1gwoz3U3ibqlQBgrlxFvcQI1yqvUbqfTM3u5KBA3wZ8qHx5mkBv7IjCoyi3WykOJ_e2YnNpoWFrWCCTDIitnchTHBR4YtTvnAmBIA_x9RDAqeHAJNtyWh1Wxg"
}
```

Field requirements:

- `id` *(string, optional)*: Payment ID matching `i` from the PoS's `PaymentRequest`. Payers SHOULD omit `id` when it has no value rather than encoding JSON `null`; Numo treats `"id": null` as omitted per NUT-18.
- `token` *(string, required)*: A NUT-00 serialized Cashu token (`cashu[version][token]`, **without** a `cashu:` URI prefix), encoded using **V4 (`cashuB`) or a newer token version** defined in NUT-00. The mint URL, currency unit, optional memo, proofs, and any proof metadata (such as spend info and short keyset IDs) are all carried inside `token`.
- **Prohibition on mixing formats:** A payload MUST NOT combine `token` with legacy payload fields (`mint`, `unit`, `proofs`, `memo`). Numo MUST reject payloads that do (and does NOT fall back to naked-token extraction for them).

**Legacy NUT-18 proofs payload (backwards compatibility):**

For backwards compatibility with wallets implementing legacy NUT-18 (pre-v3 proofs), Numo also accepts the disjoint legacy JSON payload shape:

```json
{
  "id": "b7a90176",
  "memo": "Coffee payment",
  "mint": "https://mint.example.com",
  "unit": "sat",
  "proofs": [
    {
      "amount": 100,
      "id": "009a1f293253e41e",
      "secret": "...",
      "C": "02..."
    }
  ]
}
```

- `id` and `memo` are optional (`null` values are treated as omitted); `mint`, `unit`, and `proofs` are required.
- Payments carrying v3 proofs MUST use the `{"id"?, "token"}` format above.

**Detection and dispatch (`NdefHostCardEmulationService.handleReceivedNdefMessage` + `CashuPaymentHelper`):**

1. `NdefHostCardEmulationService` calls `CashuPaymentHelper.parsePaymentRequestPayload(message)` **first**, before legacy naked-token extraction.
2. `parsePaymentRequestPayload` trims surrounding whitespace and classifies any JSON-object input (starting with `{`):
   - **`TokenPayload`**: has `"token"` (a V4 `cashuB` or newer NUT-00 token without a `cashu:` prefix), no legacy fields (`mint`, `unit`, `proofs`, `memo`), and optional string/`null` `"id"`.
   - **`LegacyProofsPayload`**: has no `"token"` key and contains non-blank strings `"mint"` and `"unit"`, a JSON array `"proofs"`, and optional string/`null` `"id"` and `"memo"`.
   - **`Invalid`**: malformed or truncated JSON objects, incomplete JSON objects missing required payload fields, or payloads violating NUT-18 rules (e.g., mixing `"token"` with any of `mint`/`unit`/`proofs`/`memo`, including a `cashu:` URI prefix, using a V3 `cashuA` token in `"token"`, or supplying a non-string `id`/`memo`). `NdefHostCardEmulationService` rejects these immediately via `paymentCallback.onCashuPaymentError(...)` and **does not** fall back to naked-token extraction.
   - **`null`**: reserved for unstructured legacy input (not starting with `{`), which may fall back to legacy naked-token extraction.
3. Valid `TokenPayload` and `LegacyProofsPayload` JSON strings are forwarded to `paymentCallback.onPaymentRequestPayloadReceived(payloadJson)`.
4. Request ID (`id` vs `i`) validation & redemption:
   - Before local redemption or BTCPay forwarding, if both the payload's `id` and the active NUT-18 request's `i` are present and differ, Numo rejects the payload. Omitted (or JSON `null`) `id` values remain accepted for backwards compatibility with older wallets.
   - **Local wallet mode** (`CashuPaymentHelper.redeemFromPRPayloadWithSwap`):
     - For `TokenPayload`: unwraps `token` and delegates to `redeemTokenWithSwap(...)`, validating unit, amount (`>= expectedAmount`), and mint, resolving short keyset IDs against the mint's keysets (both for known mints via CDK `Wallet.receive` and for unknown mints via temporary-wallet keyset refresh before `SwapToLightningMintManager`).
     - For `LegacyProofsPayload`: strips `null` `id`/`memo` (per NUT-18), coerces string-encoded numeric amounts, deserializes via `org.cashudevkit.PaymentRequestPayload.fromString(...)`, and redeems via `redeemProofsWithSwap(...)`.
   - **BTCPay mode** (`BTCPayPaymentService.redeemPaymentRequestPayload`):
     - Rejects `Invalid` payloads and conflicting `id` values immediately without sending an HTTP request.
     - Strips `null` `id` (injecting the invoice's payment request `id` if omitted) and POSTs the JSON to the payment request's HTTP POST endpoint (`/cashu/pay-invoice-pr`).
     - Falls back to `/cashu/pay-invoice` with the unwrapped `token` **only** when the server explicitly rejects the new format (e.g., 400/422 missing legacy fields / unsupported payload format, or 404/405/415 endpoint rejection). On timeouts or 5xx responses, checks invoice status first and leaves uncertain payments pending without triggering a second submission.

### 5.4 Legacy Naked Cashu Token Extraction (Backwards Compatibility)

> **Backwards compatibility note:** Earlier versions of this specification had payers write a naked Cashu token (`cashuA...` / `cashuB...` / `crawB...`) directly instead of a NUT-18 `PaymentRequestPayload`. Numo retains full support for receiving naked tokens so existing wallets continue to work, **but new and updated payer implementations MUST send a NUT-18 `PaymentRequestPayload` (`{"id"?, "token": "cashuB..."}`, Section 5.3).**

If `CashuPaymentHelper.parsePaymentRequestPayload(message)` returns `null` (i.e., the message is not a `PaymentRequestPayload` JSON object), `NdefHostCardEmulationService` falls back to `CashuPaymentHelper.extractCashuToken(message)`.

A string is treated as a legacy **Cashu token** if any of the following holds:

1. The entire string is already a token:
   - `text` starts with `"cashuA"`, `"cashuB"`, or `"crawB"`.

2. URL fragment form:
   - `text` contains `"#token=cashu"`.
   - `tokenStart = indexOf("#token=cashu")`, `cashuStart = tokenStart + 7`, `token = text.substring(cashuStart)`.

3. URL parameter form:
   - `text` contains `"token=cashu"`.
   - `tokenStart = indexOf("token=cashu")`, `cashuStart = tokenStart + 6`, ending at the first `&` or `#` after `cashuStart` (or end of string).

4. Free‑text form:
   - Substring `"cashuA"`, `"cashuB"`, or `"crawB"` anywhere in `text`, ending at the first whitespace or one of `"`, `'`, `<`, `>`, `&`, `#`, or end of string.

If a legacy token is extracted, it is forwarded to `paymentCallback.onCashuTokenReceived(cashuToken)` and redeemed via `CashuPaymentHelper.redeemTokenWithSwap(...)` (local mode) or `BTCPayPaymentService.redeemToken(...)` (BTCPay mode).

If neither a `PaymentRequestPayload` nor a legacy Cashu token is found, the message is ignored and no payment is processed.

---

## 6. Payer‑Side Protocol: Exact APDU Sequences

This section consolidates the behavior above into the exact sequences a **payer**
should send to interact with this implementation.

### 6.1 Reading the Payment Payload

Assume the PoS has already called `setPaymentRequest(paymentRequest, amount)` and
thus prepared an outgoing NDEF message.

1. **SELECT NDEF Application**

   ```text
   00 A4 04 00 07 D2 76 00 00 85 01 01 00
   → 90 00
   ```

2. **SELECT CC File (optional, for discovery)**

   ```text
   00 A4 00 0C 02 E1 03
   → 90 00

   00 B0 00 00 0F
   → 00 0F 20 00 3B 00 34 04 06 E1 04 70 FF 00 00 90 00
   ```

   From this, confirm:
   - CC length 15
   - NDEF File ID `E1 04`
   - Max NDEF size `0x70FF` (28,671 bytes)

3. **SELECT NDEF File**

   ```text
   00 A4 00 0C 02 E1 04
   → 90 00
   ```

   At this moment, the PoS sets `selectedFile` to the synthesized Type 4 NDEF
   file containing:

   ```text
   [NLEN high][NLEN low][NDEF Text record bytes...]
   ```

4. **READ NDEF Header (NLEN)**

   ```text
   00 B0 00 00 02
   → [NLEN high][NLEN low] 90 00
   ```

   Example: if NLEN = `0x0030` (48 bytes), response is:

   ```text
   00 30 90 00
   ```

5. **READ NDEF Body (one or more chunks)**

   - Total file length to read = `NLEN` bytes at offset 2.
   - Any `Le` from `1..255` (or `0` = 256) is accepted.

   Example for NLEN = `0x0030` (48 bytes):

   ```text
   00 B0 00 02 30
   → [48 bytes of NDEF record] 90 00
   ```

The payer then parses the NDEF message:

- NDEF file framing: Type 4 header (already known from NLEN).
- Single Text record with language `"en"` and text = the payment payload string
  (e.g., `"BITCOIN:?LIGHTNING=...&CREQ=CREQB1..."`, `"creqA..."`, or `"lnbc..."`).

### 6.2 Writing a `PaymentRequestPayload` Back to the PoS

To fulfill a Cashu payment request over NFC, the payer constructs a **NUT-18 `PaymentRequestPayload`** JSON object and writes a **new Type 4 NDEF file** into the PoS’ receive buffer via UPDATE BINARY.

**Precondition:** `setPaymentRequest(...)` has enabled `processIncomingMessages`.

#### 6.2.1 Ensure NDEF File is Selected

The PoS only allows UPDATE BINARY if `selectedFile != null` and is not equal to
the CC file. If the NDEF file is not already selected in the current ISO-DEP session:

```text
00 A4 04 00 07 D2 76 00 00 85 01 01 00   (SELECT AID)
→ 90 00

00 A4 00 0C 02 E1 04                     (SELECT NDEF file)
→ 90 00
```

#### 6.2.2 Construct the NDEF Message Containing the `PaymentRequestPayload`

Serialize the NUT-18 `PaymentRequestPayload` as UTF-8 JSON carrying the optional `id` (omitted when unset) and a NUT-00 V4 (`cashuB`) or newer serialized `token` (without a `cashu:` URI prefix):

```json
{"id":"a1b2c3d4","token":"cashuBo2FtcWh0dHBzOi8vbWludC50ZXN0YXVjc2F0YXSBomFpSAIlRqsKLe6fYXCBpGFhCGFzeEIwMjQwYzE4NmYzZTE5ZjZmOGNkMDBkYjgxYzUyNjZkNWM3NGRkY2E0OGZmODQ4ZWZkMGUzZTEyNWIyODQ2ZjMwZDlhY1gwoz3U3ibqlQBgrlxFvcQI1yqvUbqfTM3u5KBA3wZ8qHx5mkBv7IjCoyi3WykOJ_e2YnNpoWFrWCCTDIitnchTHBR4YtTvnAmBIA_x9RDAqeHAJNtyWh1Wxg"}
```

Wrap the UTF-8 JSON bytes in a **single NDEF record** using **either**:

1. **NDEF Text record (`TNF = 0x01`, type `"T"` / `0x54`)**:
   - Payload = `[statusByte = 0x02][ 'e' ][ 'n' ][ UTF-8 JSON bytes... ]`.
   - Record header:
     - If `payload.length <= 255`: Short Record (`header = 0xD1`, 1-byte `payload.length`).
     - If `payload.length > 255`: Normal Record (`header = 0xC1`, 4-byte big-endian `payload.length`).

   ```text
   // Normal Text record (payload.length > 255):
   [0xC1][0x01][PL3][PL2][PL1][PL0][0x54][0x02]['e']['n'][UTF-8 JSON bytes...]
   ```

2. **NDEF MIME Media record (`TNF = 0x02`, type `"application/json"`)**:
   - Type = ASCII `"application/json"` (`typeLength = 0x10` = 16 bytes).
   - Payload = `[ UTF-8 JSON bytes... ]` (no status byte or language code).
   - Record header:
     - If `payload.length <= 255`: Short Record (`header = 0xD2`, 1-byte `payload.length`).
     - If `payload.length > 255`: Normal Record (`header = 0xC2`, 4-byte big-endian `payload.length`).

   ```text
   // Normal MIME record (payload.length > 255):
   [0xC2][0x10][PL3][PL2][PL1][PL0]["application/json"][UTF-8 JSON bytes...]
   ```

Wrap the resulting NDEF record in Type 4 NDEF file framing:

```text
full[0] = (NLEN >> 8) & 0xFF
full[1] = NLEN & 0xFF
full[2..] = NDEF record bytes
```

#### 6.2.3 Write NLEN and Body – Valid APDU Patterns

The implementation accepts **three patterns** for writing a complete NDEF message into `ndefData`:

##### Pattern A: Header (NLEN) first, then body in one or more chunks

1. Write NLEN at offset 0:

   ```text
   00 D6 00 00 02 [NLEN high][NLEN low]
   → 90 00
   ```

2. Write body bytes starting at offset 2 using as many UPDATE BINARY APDUs as
   desired, provided `offset + Lc <= 65536` each time.

   For example, if NLEN = `0x012C` (300 bytes) written in 52-byte chunks:

   ```text
   00 D6 00 02 34 [bytes 0..51]
   → 90 00
   ...
   00 D6 01 06 28 [bytes 260..299]
   → 90 00
   ```

   Once the last UPDATE satisfies `(offset + Lc) >= (NLEN + 2)`,
   `processMessageAndReset` is triggered.

##### Pattern B: “Set NLEN=0, then body, then final NLEN” (NFC Forum standard)

1. Set NLEN to 0 at offset 0:

   ```text
   00 D6 00 00 02 00 00
   → 90 00
   ```

2. Write the body starting at offset 2 in one or more chunks as in Pattern A.

3. Finally write the **real NLEN** at offset 0:

   ```text
   00 D6 00 00 02 [NLEN high][NLEN low]
   → 90 00
   ```

   At this point:
   - `Lc == 2` and `newLength > 0`.
   - The body region `[2 .. NLEN+1]` contains non‑zero data.
   - `hasNonZeroData` returns true.
   - `processMessageAndReset` is invoked and the NDEF is parsed.

##### Pattern C: NLEN + body together starting at offset 0 (single-shot or multi-chunk)

1. Write `[NLEN high][NLEN low]` plus the first bytes of the NDEF record starting at offset 0:

   ```text
   00 D6 00 00 Lc [NLEN high][NLEN low][first (Lc - 2) bytes of NDEF record]
   → 90 00
   ```

2. If the entire message fit in that single APDU (`Lc >= NLEN + 2`), processing triggers immediately.
3. Otherwise, write remaining chunks at subsequent offsets (`Lc`, `2*Lc`, ...) until `(offset + Lc) >= (NLEN + 2)`, at which point `processMessageAndReset` is triggered.

#### 6.2.4 Resulting Processing on PoS

- The parsed payload string is delivered to `NdefHostCardEmulationService.handleReceivedNdefMessage`.
- `CashuPaymentHelper.parsePaymentRequestPayload` validates the NUT-18 `PaymentRequestPayload` JSON:
  - If it violates NUT-18 rules (e.g. mixes `token` with `mint`/`unit`/`proofs`/`memo`, or includes a `cashu:` URI prefix / V3 `cashuA` token in `token`), `paymentCallback.onCashuPaymentError(...)` is invoked immediately without falling back to naked-token extraction.
  - Otherwise (`TokenPayload` or legacy `LegacyProofsPayload`), `paymentCallback.onPaymentRequestPayloadReceived(payloadJson)` is invoked.
- `PaymentRequestActivity` immediately clears the active HCE payment request (`clearPaymentRequest()`, disabling further incoming NDEF messages for this checkout), transitions the UI to the processing state, and redeems the payment via:
  - `CashuPaymentHelper.redeemFromPRPayloadWithSwap(...)` (local CDK wallet, with short keyset ID resolution and optional swap-to-Lightning-mint for unknown mints), or
  - `BTCPayPaymentService.redeemPaymentRequestPayload(...)` (BTCPay / BTCNutServer `/cashu/pay-invoice-pr`, with `/cashu/pay-invoice` fallback for older BTCNutServer instances when redeeming a `TokenPayload`).
- On failure, the PoS displays the payment error state to the merchant.

#### 6.2.5 Backwards Compatibility (Legacy Proofs Payloads & Naked Tokens)

For retrocompatibility with older wallets, Numo continues to accept:

1. **Legacy NUT-18 proofs payloads** (`{"id"?, "memo"?, "mint", "unit", "proofs"}`) for pre-v3 proofs in a Text (`"T"`) or `application/json` MIME record (must not be combined with `"token"`).
2. **Legacy naked Cashu tokens** *(deprecated for new payers)* when the first record is:
   - A Text record (`"T"`) containing a naked Cashu token (`"cashuA..."`, `"cashuB..."`, `"crawB..."`) or a URL containing `#token=cashu...` / `token=cashu...`.
   - A URI record (`"U"`) whose decoded URI contains `#token=cashu...` or `token=cashu...`.
   - A MIME Media record (`TNF = 0x02`, type `"application/octet-stream"`) containing raw binary Cashu token bytes (`Token.fromRawBytes`).

When a legacy naked token is received, `NdefHostCardEmulationService` extracts it via `CashuPaymentHelper.extractCashuToken` and invokes `paymentCallback.onCashuTokenReceived(cashuToken)`, which redeems it via `CashuPaymentHelper.redeemTokenWithSwap(...)` (local mode) or `BTCPayPaymentService.redeemToken(...)` (BTCPay mode).

---

## 7. Summary

From the **payer (reader)** perspective, the exact protocol to interoperate with
this implementation is:

1. **Select the NDEF application** with the AID `D2 76 00 00 85 01 01` using the
   APDU `00 A4 04 00 07 D2 76 00 00 85 01 01 00`.
2. Optionally **read the CC file** at file ID `E1 03` to discover that the NDEF
   file ID is `E1 04` and the advertised size and MLe/MLc.
3. **Select the NDEF file** (`00 A4 00 0C 02 E1 04`) and **READ BINARY** to obtain
   the payment request NDEF (Text record with `"en"` + the payment payload string
   like `"BITCOIN:?..."`, `"creqA..."`, or `"lnbc..."`).
4. Parse the payload off-tag to identify whether it is a Unified BIP-321 URI, a
   Cashu payment request, or a Lightning invoice, and construct a NUT-18
   `PaymentRequestPayload` JSON object (`{"id":...,"token":"cashuB..."}`, omitting
   `id` when unset, using a NUT-00 V4 `cashuB` or newer serialized token without a
   `cashu:` prefix, and never mixing `token` with legacy fields).
5. **Select the NDEF file again (if needed)** and **UPDATE BINARY** to write a
   complete Type 4 NDEF file containing a single **Text** (`"T"`) or **JSON MIME**
   (`"application/json"`) record carrying the UTF-8 `PaymentRequestPayload` JSON
   (using Normal Record framing `SR = 0` whenever payload length exceeds 255 bytes),
   using Pattern A (NLEN then body), Pattern B (NLEN=0, body, final NLEN), or
   Pattern C (NLEN + body chunks from offset 0).
   *(Legacy NUT-18 `{mint, unit, proofs}` payloads and naked Cashu tokens in Text, URI, or `application/octet-stream` MIME records remain accepted for backwards compatibility.)*
6. The PoS processes this message asynchronously and responds to all valid UPDATE
   BINARY APDUs with `90 00` regardless of payment outcome.

This document is a direct formalization of the current implementation and avoids
any speculative behavior beyond what the code actually does.
