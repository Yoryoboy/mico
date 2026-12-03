# App UI: control Mico from the tablet

Redesign the Android app so every control-channel setting (mute, gain, NS/AGC/AEC) is
operable on the tablet itself, with a modern, light, animated UI. Worktree: `../mico-ui`, branch `feat/app-ui`.

## Specs

- S1: "construir mejor la interfaz gráfica de la aplicación y yo poder controlarlo desde la aplicación"
- S2: "que pues moderno se vea bonito fácil de usar para que yo no tenga que recordarme esos comandos y yo lo puedo entonces todo manejar desde la misma tablet"
- S3: "que tenga iconos, que tenga motion, que sea eficiente, que no pese Que sea moderno"
- S4: The commands to cover from the app, as listed to the user: status, mute/unmute, gain (absolute -30..30 dB and ± steps), `ns`, `agc`, `aec` on/off; effects the tablet lacks show as unavailable ("no disponible en esta tablet").

## Tasks

- T1 [S1-S4] Design directions in `design/app-control/` (gentle-design, HTML artboards) — route: worker — commit: see git log (docs(design))
- T2 [S1-S4] Implement `design/app-control/04-mute-hero-plus.html` exactly in the Android app (landscape, portrait, one-third) — route: worker — commit: pending

## Log

- L1: "vale perfecto entonces si todo se hace desde la tablet me gustaría que un nuevo word 3 ahora trabajemos en que todos esos comandos que me pusiste está perfecto entonces hacerle ya construir mejor la interfaz gráfica de la aplicación y yo poder controlarlo desde la aplicación me interesa que pues moderno se vea bonito fácil de usar para que yo no tenga que recordarme esos comandos y yo lo puedo entonces todo manejar desde la misma tablet. Pensemos bien, quiero que pienses bien la interfaz Esto, que tenga iconos, que tenga motion, que sea eficiente, que no pese Que sea moderno, etc."
- L2: Decision (agent): design first with 3 directions before any app code; the user picks one.
- L3: T1 design directions written to `design/app-control/` (manifest `design.json`): `01-mute-hero.html` (Héroe de silencio), `02-dashboard.html` (Tablero), `03-side-strip.html` (Franja de una mano); each shows streaming, waiting, muted, silenced-by-Android and stopped states, AGC unavailable, a PC-change preview, portrait (and split-screen in 03), plus Motion notes. None chosen yet.
- L4: User feedback on the directions: "A priori la interfaz que más me gusta es la primera, la del mute humor. Solo que sí le quitaría ciertas cositas. Por ejemplo, siento que tiene mucho texto que se sobreentiende en la UI. Le quitaría, por ejemplo, el texto que dice toca para silenciar la PC, deja de recibir tubos al instante, lo de gira o toca el dial, eso no hace falta. Como que sí, le quitaría un poco de texto que ya la UI sugiere. Sin embargo, hay otras cositas que me gustan de los otros diseños y es lo siguiente. Por ejemplo, del dashboard me gusta mucho que se vea el nivel que está recibiendo y que te avise si hay saturación. Eso me encanta. Y por ejemplo, de la tercera, del sidestrip, me encanta que tenga una opción de un tercio. ¿Podrías hacerme una nueva propuesta donde la base sea el Mute Hero, pero incluyendo los cambios que me gustan de las otras dos cosas?"
- L5: New artboard `design/app-control/04-mute-hero-plus.html` (Héroe de silencio+) added to `design.json` per L4: 01 as base with hint text removed (accessible names kept), 02's sent-level meter with a held saturation lamp (dial arc turns red while clipping), and 03's one-third mode beside Moonlight (review panel: landscape / un tercio / portrait). 01-03 unchanged; none chosen yet.
- L6: User chose 04: "perfecto, implementa asi tal cual". `design/app-control/04-mute-hero-plus.html` is the chosen artboard for T2; 01-03 are alternatives.
- L7: T2 implemented (uncommitted, worktree `feat/app-ui`): `MainActivity` rebuilt with plain Views/XML/VectorDrawables per 04 — mute hero (AVD mic→tachado, colour fade, waves), `LevelMeter` (24 segments, 1 s peak hold) with the «Saturación» lamp held 1.5 s (dial arc red), `GainDial` (Canvas, drag live + persist on release, ±/0 dB via STEP/SET, TalkBack range actions, keys), effect chips (on/off/Según Android/No disponible), «Conexión» sheet (service, battery, token+Copiar, port, IPs), PC-change beat + «Desde la PC» notice, reduced motion via `ValueAnimator.areAnimatorsEnabled()`. Layouts: `layout/` (one-third, < 600dp), `layout-w600dp/` (portrait), `layout-w1000dp/` (landscape). Capture loop publishes per-chunk peak + clip (`Pcm.scale`/`Pcm.level` → `LevelTap`, allocation-free), polled at ~15 Hz only while resumed. Pure logic in `UiModel.kt` with JVM tests (`LevelTest`, `UiModelTest`). Covers S1-S4.
- L8: User tested on the tablet: "Los controles están funcionando bien. Ahí tengo abierto la pantalla. Si veo que los iconos que están a los lados del micrófono quedaron cortados, no sé si puedo tomar un screenshot. Pero si hay algo que noto, la supresión de ruido no hace nada. Es decir, lo prendí, lo apague y se escucha exactamente igual."
- L9: Evidence (parent): screenshot /tmp/mico-ui-2.png shows the hero's wave arcs clipped at top/bottom and at the outer edge, and the meter showing ~1 segment while the PC source measured RMS ~6500-10000. dumpsys media.audio_flinger: NS "Qualcomm Fluence" and AEC are attached to the recorder session and Enabled=y (flags: conn. mode preproc, hardware acceleration tunneled), but the input thread's source is AUDIO_SOURCE_MIC. PC-side RMS with ns on vs off: 7289/8246, 6642/6475, 8705/10038 — no consistent effect. Hypothesis: the Qualcomm HAL applies Fluence NS/AEC only on the VOICE_COMMUNICATION capture path.
