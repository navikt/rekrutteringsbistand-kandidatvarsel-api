# Maskere fødselsnummer i feilloggen fra KafkaRapid

Når `publiserPåRapid` ikke får publisert `minsideVarselSvar` på `toi.rapid-1`, skal fødselsnummeret ikke havne i åpen applikasjonslogg. Vi løser det med et filter i logback-oppsettet. Kafka-nøkkelen og partisjoneringen er uendret.

Saken kommer fra Trello-kortet <https://trello.com/c/YID3ypva>.

## Problem

`publiserPåRapid` i `MinsideServices.kt` bruker `mottakerFnr` som Kafka-nøkkel. Feiler publiseringen, logger `KafkaRapid.publishRecordsInBulk` i tbd-libs (`com.github.navikt.tbd-libs:rapids-and-rivers:20261029.1843`) nøkkelen uten `TEAM_LOGS`-markør:

```kotlin
log.error(
    "failed to produce message index=$index of ${messages.size}, key=${record.key}: {}",
    err.message,
    err,
)
```

Loggingen kom inn i tbd-libs 11. august 2026, og den er uendret på `main` i `navikt/tbd-libs`. En oppgradering fikser den derfor ikke.

De andre publish-kallene i appen (`KandidatCvDeltMedArbeidsgiverBehovLytter` og `KandidatLukketKandidatlisteBehovLytter`) bruker `stillingsId` som nøkkel.

## Løsning

`MaskerKafkaRapidNokkelFilter` er et `TurboFilter` som er registrert i `src/main/resources/logback.xml`. Det reagerer bare på meldinger fra loggeren `com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid` som starter med `failed to produce message`. Filteret gjør tre ting:

- stopper den opprinnelige hendelsen
- logger hele meldingen med nøkkel og exception på nytt med `TEAM_LOGS`-markør, slik at den bare går til team-logs
- logger en kopi i åpen logg der nøkkelen er byttet ut med `key=<maskert>`. Kopien har bare exception-typene i årsakskjeden, ikke meldinger eller stacktrace, fordi en exception-melding også kan inneholde nøkkelen

Vi har bestemt at vi ikke bytter Kafka-nøkkel, og at fiksen ikke skal avhenge av andre team. Derfor valgte vi bort to andre løsninger:

- Fiks i tbd-libs. Vi ville vært avhengige av at et annet team endrer biblioteket og lager en ny release.
- Bytte Kafka-nøkkel til for eksempel `varselId`. Det endrer partisjoneringen på `toi.rapid-1`, og vi måtte avklart med konsumentene om de trenger at meldinger for samme person havner på samme partisjon.

### Hvorfor et TurboFilter

Ingen andre Toi-apper bruker et filter som maskerer eller skriver om loggmeldinger. Vi sjekket `rekrutteringsbistand-kandidat-api`, `rekrutteringsbistand-stilling-api`, `rekrutteringsbistand-kandidatsok-api`, `toi-deling-av-cv-api`, `toi-cvdeling-samtykkestatus`, `rekrutteringstreff-backend` og appene i `toi-rapids-and-rivers`.

I Toi logger appkoden personopplysninger med `TEAM_LOGS`-markør. I logback-oppsettet sender et `EvaluatorFilter` med `OnMarkerEvaluator` meldinger med markør til team-logs og resten til stdout. `toi-rapids-and-rivers` har i tillegg et felles bibliotek, `technical-libs/logging`, med `TeamLog` og tester som sjekker oppsettet for team-logs.

Det mønsteret virker ikke her, fordi tbd-libs logger uten markør og vi ikke styrer den koden. Et vanlig filter på en appender kan bare slippe gjennom eller stoppe meldingen. Stopper vi den i stdout, får heller ikke team-logs den, fordi team-logs bare tar imot meldinger med markør. Et `TurboFilter` kjører før appenderne. Det kan stoppe den opprinnelige meldingen og logge den på nytt med markør, og i tillegg logge en maskert kopi.

Ulempen er at filteret er avhengig av teksten i feilmeldingen fra tbd-libs. `KafkaRapidFeilloggTest` feiler hvis teksten endres (se under).

## Test

`KafkaRapidFeilloggTest` bruker ekte `KafkaRapid` mot en broker som ikke finnes (`localhost:1`, `max.block.ms=200`), og laster prod-oppsettet for logback. Testen sender hendelsene gjennom filtrene på konsollappenderen og koder dem til JSON. Deretter sjekker den at fødselsnummeret ikke finnes i noe av det som går til åpen logg. Den sjekker også at team-logs får nøkkelen og exception, og at åpen logg får `key=<maskert>` og exception-typene uten stacktrace. Testen lukker Kafka-klientene selv og kjører med `@Isolated`, fordi den endrer den globale logback-konteksten.

En egen test sjekker nøkler med `{}`, kolon, linjeskift og `key=<maskert>`, og en exception uten melding. `LogbackKonfigurasjonTest` sjekker at appenderne i Nais sender `TEAM_LOGS`-hendelser bare til team-logs og andre hendelser bare til konsollen.

Testen var rød før filteret og er grønn etter. Endrer tbd-libs teksten i feilmeldingen, feiler testen, og da må filteret oppdateres.

## Uavhengig review

`nav-pilot-opus` med GPT-6.3 Astra gjennomgikk commit `9062a615` mot `main`. Implementeringen ble gjort med Claude Opus 5.5. Revieweren gikk gjennom kildekoden til tbd-libs, Kafka-klienten og Logback og fant ingen blokkerende feil. Vi rettet alle funnene:

| # | Alvor | Funn | Slik løste vi det |
|---|---|---|---|
| 1 | Bør fikses | Testen lukket ikke Kafka-klientene. `KafkaRapid` lukker ikke producer og consumer når den ikke er startet. | Testen henter producer og consumer med refleksjon og lukker dem i `finally`. |
| 2 | Bør fikses | Åpen logg fikk hele exception-kjeden. En exception-melding kan inneholde nøkkelen, og testen sjekket bare den øverste meldingen. | Åpen logg får bare exception-typene i årsakskjeden. Testen koder åpen logg til JSON og sjekker hele linja. |
| 3 | Bør fikses | Testen sjekket markøren, ikke hvor appenderne faktisk sendte hendelsene. | Testen bruker filtrene på konsollappenderen. En ny test i `LogbackKonfigurasjonTest` sjekker rutingen til konsoll og team-logs i Nais. |
| 4 | Valgfritt | Maskeringen var mer komplisert enn nødvendig, og sperren mot gjentatt logging var avhengig av meldingsteksten. | Vi fjernet regexen og bruker `substringBefore("key=")`. Sperren bruker `ThreadLocal`. En ny test dekker nøkler med `{}`, kolon, linjeskift og `key=<maskert>`. |
| 5 | Valgfritt | `listOfNotNull` fjernet argumenter som var null med vilje. | Argumentene sendes videre uendret. Testen dekker en exception uten melding. |
| 6 | Valgfritt | Testen nullstiller den globale logback-konteksten. | Testen kjører med `@Isolated`. |

Revieweren påpekte også at Kafka-produceren kan logge hele recorden, med nøkkel, på `TRACE`. Prod-oppsettet logger på `INFO`. Vi har ikke funnet noe i appen eller Nais-manifestet som endrer nivået for Kafka mens appen kjører, og oppsettet blir verken lest på nytt eller er tilgjengelig via JMX. En test i `LogbackKonfigurasjonTest` laster prod-`logback.xml`, både i og utenfor Nais. Den feiler hvis `org.apache.kafka`, `KafkaProducer` eller en logger som er satt opp under `org.apache.kafka.`, logger på `TRACE` eller `DEBUG`. Testen dekker ikke en annen konfigurasjonsfil, for eksempel via `-Dlogback.configurationFile`, eller nivåer som endres i koden.

Vi vurderte også å la filteret sende `TRACE` og `DEBUG` fra `org.apache.kafka` til team-logs. Det ble mye kode for en risiko vi kan stoppe med en test, så vi valgte testen.

### Review av testen for Kafka-nivået

`nav-pilot-opus` med GPT-6.3 Astra gjennomgikk branchen på `b29101d` mot `main`. Revieweren fant ingen blokkerende feil, bekreftet at rettelsene fra første review fortsatt gjelder, og anbefalte å beholde testen i stedet for filterregelen.

| # | Alvor | Funn | Slik løste vi det |
|---|---|---|---|
| 1 | Bør fikses | Testen sjekket bare fire navngitte loggere. En egen nivåinnstilling for for eksempel `ClassicKafkaConsumer` ble ikke fanget. | Testen sjekker `org.apache.kafka`, `KafkaProducer` og alle loggere som er satt opp under `org.apache.kafka.`. |
| 2 | Bør fikses | Dokumentet sa at nivået bare kan endres i `logback.xml`. | Avsnittet over sier nå hva testen dekker og ikke dekker. |
| 3 | Valgfritt | Testnavnet lovet mer enn testen sjekket. | Nytt testnavn. |
| 4 | Valgfritt | `Marker.contains(Marker)` i filteret er deprecated. | Filteret sammenligner markørnavnet. I SLF4J 2 kan markører ikke ha barn, så det gir samme resultat. |

## Funn i loggene

Loki tar vare på loggene i omtrent 90 dager. Vi søkte etter `failed to produce message` og `key=` med 11 sifre fra 16. september til 15. desember 2026, i både dev og prod. Vi fant ingen treff for `rekrutteringsbistand-kandidatvarsel-api` eller `toi-deling-av-cv-api`. Perioden fra 11. august til 16. september er ikke sjekket.

## Andre Toi-apper

- `toi-deling-av-cv-api` har samme lekkasje. Appen bruker tbd-libs `20260823.1727`, og `SvarfristJobb` og `AktivitetskortJobb` publiserer med fødselsnummer som nøkkel.
- `toi-cvdeling-samtykkestatus` bruker samme versjon og har det samme `rapidProducer`-mønsteret, men vi fant ingen kall til det.
- `rekrutteringsbistand-kandidat-api` bruker tbd-libs, men publiserer uten nøkkel.
- Apper som bruker `com.github.navikt:rapids-and-rivers` er ikke berørt. `KafkaRapid` i `navikt/rapids-and-rivers` logger ikke nøkkelen.

## Neste steg

- Vurdere samme filter i `toi-deling-av-cv-api`.
