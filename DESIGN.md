# Numo design rules

Rules learned from design reviews with the maintainer. Read them before building or changing UI.
The tokens themselves (colours, spacing, type styles) live in `app/src/main/res/values/`:
`colors.xml`, `dimens.xml`, `styles.xml` and `themes.xml`. A why marked *inferred* was not
stated by the maintainer; treat it as a best guess.

## Spacing & layout

- **On a screen where the customer scans a QR to pay, the amount and its fiat line sit at the top
  as the headline, above the QR. The tap to pay icon goes below the QR.** On any payment screen
  the amount outranks every other word, and the labels around it are quieter and at least two
  type sizes smaller. The top placement does not apply to the tap overlay or the result screens,
  which keep the total at the bottom, where Stripe's tap screen puts it.
  Why (*inferred*): the customer checks what they are paying before they pay, so the screen reads
  in that order.
  <!-- 2026-12-05: "are you recommend amount first? i am" -->

## Motion

- **A hint that teaches a gesture (where to tap, what to scan) marks the spot. It never acts the
  gesture out with a second moving object, and it never loops. It may move once, when the screen
  becomes usable, using the app's own motion (the NFC pulse in `NfcPaymentAnimationView`, its
  `PULSE_*` constants), then it rests.** The tap overlay's waiting pulse shows a live state, not a
  hint, and keeps looping. `TapToPayHintView.pulseOnce()` is the reference.
  Why (*inferred*): acting the gesture out reads as clip art, and a loop wears thin on a screen
  the merchant opens on every sale.
  <!-- 2026-12-05: "i just don't like how bad and corny that animaiton is", about a second phone
       sliding in to tap, on a loop; then chose the version that pulses three times with the
       tap screen's own pulse and stops -->

## Tap to pay

- **Payment screens show the tap option as the tap screen's own symbol alone: the disc that
  `NfcPaymentAnimationView` draws while waiting (a faint rim, the disc with a soft shadow, four
  contactless arcs). The disc takes the tone of the surface it sits on, as the tap screen draws
  it: on a light screen a white disc with `#697386` arcs, a faint rim and a soft shadow; on a
  dark screen a `#121212` disc with white arcs. Never a dark disc on a light screen: it is the
  heaviest thing under the QR.
  Never the Material contactless icon, which is a different symbol. No drawing of the device, no
  caption about where to hold the phone, and no instruction text.** At small sizes (56dp) the
  arcs get heavier strokes and wider spacing so they stay legible. `TapToPayHintView` draws it.
  Why: people see the tap to pay icon and understand, and it has to look like the tap screen
  that follows.
  <!-- 2026-12-05: "I am not convinced about the phone layout thingy. I think it would just be
       better to put the tap2pay icon and that's it", then "Remove the text. People see the
       tap2pay and understand"; then, of the outlined Material icon: "this icon seems out of
       place? is it consistent with the payment tap to pay icon?"; then, of a near-black disc on
       the white screen: "it seems a bit too heavy", choosing the light disc -->

## Components

- **QR codes are drawn rounded. The three corner eyes get soft corners (about 1.8 modules, roughly
  6dp on a 348dp code). Each module rounds only its outer corners where no neighbour touches it
  (0.4 of a module); inside corners stay square, so shapes stay solid and scan cleanly.**
  `QrCodeGenerator.ModuleStyle.ROUNDED` draws this; `QrCodeGeneratorTest` checks that a dense
  checkout QR still reads. Animated QR frames keep square modules.
  Why: so the QR matches the rest of the app's rounded components.
  <!-- 2026-12-05: "can we add a little roundness to the qr? so it matches the app more" -->
- **A QR keeps at least four modules of white around it, the quiet zone the QR standard asks
  for. On a white screen the screen is that margin, so the QR sits flush. On a dark screen the QR
  sits on a white plate with 16dp of padding: with the code's own one-module margin that is about
  five modules, and still at least four on the largest (400dp) plate.** `QrCodeGeneratorTest`
  checks the dark plate.
  Why: so a scanner can find the code's edges. ZXing stops finding a dense checkout QR on a dark
  screen once the white around it shrinks to one module.
  <!-- 2026-12-05: "it also needs a white border, to maximize success", then "let's fix this
       based on your recomendaiton" (16dp of padding, up from 12dp) -->

## Interaction

- **Ship one default instead of variants per device model, sensor reading or detected
  condition, unless asked.**
  Why: extra variations add unnecessary complexity.
  <!-- 2026-12-05: "that's too many variations and introduced unnecessary complexity just keep
       middle" -->
