# ZebraGate 3.x – tulospalveluversio (FX9500-emulointi Zebra FX9600 -lukijassa)

ZebraGate on Java-sovellus, joka ajetaan Zebra FX9600 -RFID-lukijassa. Se lukee tunnisteet lukijalta
ja näyttää ulospäin samalta kuin vanha **FX9500 / Sirit INfinity 610**. Tulospalveluohjelma ja
"Lukijan asetukset" -sivu toimivat FX9600:n kanssa ilman muutoksia, samoilla porteilla ja komennoilla
kuin FX9500:n kanssa.

```
 Tunnisteet ──> FX9600-lukija ──LLRP 5084──> ZebraGate ──TCP 50007/50008──> Tulospalvelu (PC)
                                                     └─────────────────────> Lukijan asetukset (PC)
```

## Mitä ZebraGate tekee

- **Lukee tunnisteet** jatkuvasti lukijan antenneilta (Zebra RFID API3 / LLRP). Lukeminen ei tarvitse
  start- tai stop-komentoja.
- **Portti 50007 (komennot)**: vastaa FX9500:n komentoihin, esimerkiksi
  - `tag.db.get_and_purge()` / `tag.db.get()` / `tag.db.purge()`: tunnistemuisti, yksi rivi tunnistetta kohden
    (`tag_id`, `first`, `last`, `antenna`, `repeat`),
  - `reader.register_event(<id>, event.tag.depart)` / `event.tag.arrive`: tapahtumien tilaus,
  - `tag.reporting.depart_fields`, `tag.reporting.arrive_fields`, `tag.reporting.depart_time`,
  - `info.time` (kellon luku ja asetus), `version.sw`, `modem.diag.current_temperature`,
  - Lukijan asetukset -sivun komennot: `antennas.mux_sequence`, `antennas.N.conducted_power`,
    `antennas.max_set_conducted_power`, `antennas.port_count`, `setup.tag_volume`,
    `reader.profile.active`, `reader.profile.save(...)`, `reader.login(...)`.
- **Portti 50008 (tapahtumat)**: lähettää ensin `event.connection id = NN` ja sen jälkeen tilatut
  tapahtumat, esimerkiksi `event.tag.depart tag_id=0x..., last=2026-12-21T15:26:04.647, antenna=1`.
  Jokainen yhteys saa vain itse tilaamansa tapahtumat. Yhteyksiä saa olla useita yhtä aikaa.
- **Tunniste** on aina koko EPC muodossa `0x` + heksat isoilla kirjaimilla. Suodatusta ei ole oletuksena.
- **Aikaleima** on hetki, jolloin *lukija* näki tunnisteen (lukijan oma aikaleima), paikallisena aikana
  muodossa `yyyy-MM-ddTHH:mm:ss.SSS`. Tulospalvelun `info.time=` ei muuta lukijan kelloa: ZebraGate
  muistaa eron PC:n kelloon ja lisää sen kaikkiin lähetettäviin aikoihin.
- **Depart** lähtee, kun tunnistetta ei ole luettu `tag.depart.timeoutMs` millisekuntiin (oletus 2000,
  sama kuin FX9500).

## Lataus

Uusin versio (3.0.20) kansiossa [`dist/`](dist/):
- [ZebraGate_3.0.20.deb](https://github.com/POL1951/FX9600_tulospalvelu/raw/main/dist/ZebraGate_3.0.20.deb): asennuspaketti lukijaan (jar, config ja start/stop-skriptit)
- [ZebraGate.jar](https://github.com/POL1951/FX9600_tulospalvelu/raw/main/dist/ZebraGate.jar): pelkkä ohjelma (esim. simulaatioon PC:llä tai käsin vaihtoon `/apps/ZebraGate.jar`)

## Asennus lukijaan

1. Paketti on `ZebraGate_3.0.x.deb`. Se rakennetaan userAppPackageBuilderilla tiedostosta
   `package_input_3.0.x.txt`. Kansiossa `package_input_3.0.x` ovat jar, config ja start/stop-skriptit,
   ja skripteissä on oltava Unix-rivinvaihdot (LF).
2. **Pysäytä vanha versio ensin** (ssh `rfidadm`-tunnuksella). Muuten uusi ei käynnisty, koska vanha
   pitää portit ja lukituksen:
   ```
   sh /apps/stop_ZebraGate.sh
   ps | grep java          # jos java on vielä käynnissä: kill -9 <pid>
   ```
3. Asenna `.deb` lukijan web-käyttöliittymän sovellussivulta ja käynnistä sovellus. Käsin käynnistys
   onnistuu komennolla `sh /apps/start_ZebraGate.sh &`.
4. Tarkista, että oikea versio käynnistyi:
   ```
   grep -E "starting|FATAL" /apps/ZebraGate.log | tail -3
   ```

Asennus korvaa tiedoston `/apps/ZebraGate.config`. Omat asetukset kannattaa siksi pitää tiedostossa
`/apps/ZebraGate.settings` (katso alla), jota asennus ei muuta.

`start_ZebraGate.sh` käyttää lukijan omaa RFID-kirjastoa (`/mnt/platform/lib/Symbol.RFID.API3.jar`) ja
käynnistää ohjelman uudelleen, jos se kaatuu.

## Asetukset

Asetukset luetaan kahdesta tiedostosta. Jälkimmäinen voittaa:

1. `/apps/ZebraGate.config` tulee paketin mukana. Siinä on kaikki asetukset selityksineen.
2. `/apps/ZebraGate.settings` sisältää omat asetukset. Lukijan asetukset -sivun "Tallenna myös
   profiiliin" kirjoittaa tähän tiedostoon, ja sitä voi muokata myös käsin. Se säilyy pakettiasennusten yli.

Muutokset tulevat voimaan, kun ZebraGate käynnistetään uudelleen. Sivulta tehdyt muutokset tulevat
voimaan heti.

| Asetus | Oletus | Selitys |
|---|---|---|
| `host.ip` | 127.0.0.1 | Lukijan sisäinen osoite. Älä käytä lukijan LAN-osoitetta: luenta pysähtyisi, kun verkkokaapeli irtoaa |
| `tag.depart.timeoutMs` | 2000 | Depart, kun tunnistetta ei ole luettu näin moneen ms:iin |
| `tag.resend.minSec` | 0 | Sama tunniste ilmoitetaan uudelleen vasta näin monen sekunnin päästä (0 = joka ohitus) |
| `antennas.mux_sequence` | (kaikki) | Käytettävät antennit, esim. `1 2` |
| `antennas.N.conducted_power` | 0 | Antennin N teho 0,1 dBm:n yksiköissä (150 = 15,0 dBm). FX9600: 100–292. 0 = lukijan oma |
| `antenna.power.dbm` | – | Kaikkien antennien teho dBm:inä (jos antennikohtaista ei ole) |
| `setup.tag_volume` | – | Arvioitu tunnistemäärä kentässä (`1`, `1_4`, `4_8` … `1024_2048`) |
| `reader.session` | – | Gen2-sessio 0–3. 1 tai 2 vähentää saman tunnisteen toistolukuja |
| `reader.autoRestart` | false | false = ei automaattisia uudelleenkäynnistyksiä (ks. "Jos yhteys lukijaan katkeaa"). true = vanha tapa: yhteys ja ohjelma käynnistetään uudelleen itsestään |
| `reader.noReadProbeSec` | 60 | Jos lukuja ei tule näin moneen sekuntiin, tarkistetaan luentaa keskeyttämättä, että lukija vastaa ja radio on päällä. Epäonnistunut tarkistus = yhteys katkennut (0 = pois) |
| `reader.noReadReconnectSec` | 0 | Vain kun autoRestart=true: yhteys avataan uudelleen aina, kun lukuja ei tule näin moneen sekuntiin, myös tyhjällä kentällä (3.0.9–3.0.15). 0 = pois |
| `event.keep.maxMin` | 120 | Verkkokatkon aikana syntyneet depart-tapahtumat säilytetään näin monta minuuttia (0 = ei säilytetä) |
| `event.keep.maxEvents` | 20000 | Säilytettävien tapahtumien enimmäismäärä yhteyttä kohden. Sen yli vanhimmat pudotetaan |
| `time.zone` | Europe/Helsinki | Aikavyöhyke, kunnes tulospalvelu lähettää `info.time=` |
| `time.source` | auto | `auto` = lukijan aikaleima, `host` = käsittelyhetki |
| `gpi.read.port` | 1 | Tulo (GPI), joka sallii lukemisen. 0 = ei käytössä, luetaan aina |
| `gpi.read.state` | high | Tulon tila, jossa luetaan: `high` = tulo auki, `low` = tulo kytketty maahan |
| `gpo.tag.port` | 1 | Lähtö (GPO), joka antaa pulssin uudesta tunnisteesta. 0 = ei käytössä |
| `gpo.tag.pulseMs` | 1000 | Pulssin pituus millisekunteina (vähintään 50) |
| `gpo.tag.state` | high | Lähdön tila pulssin aikana (`high` / `low`). Vaihda, jos rele toimii väärin päin |
| `led.onRead` | false | Sovellus-LED palaa vihreänä, kun lukuja tulee. Vaatii `reader.admin.user` ja `reader.admin.password` (vain lukijan omaan tiedostoon, ei GitHubiin) |
| `log.commands` / `log.events` | false | Kirjaa lokiin kaikki komennot / tapahtumat (vianetsintään) |
| `tag.raw.prefix`, `tag.raw.length.min/max` | – | Valinnainen tunnistesuodatin |

Esimerkki `/apps/ZebraGate.settings`:
```
antennas.mux_sequence=1
antennas.1.conducted_power=150
tag.resend.minSec=30
```

## Käyttö

- **Tulospalvelu**: lukijan osoitteeksi FX9600:n IP. Muita muutoksia ei tarvita.
- **Lukijan asetukset** -sivu: lukijan osoitteeksi FX9600:n IP. Salasanalla ei ole merkitystä.
  Asetukset-välilehdellä säädetään antennit, tehot, tag_volume ja depart_time. Tunnisteet-välilehti
  näyttää luennat reaaliajassa. Pidä sivu auki vain säätäessä, koska se kyselee lukijaa 2 sekunnin välein.
- Pidä lukijan oma web-käyttöliittymä suljettuna kilpailun aikana. Se kuormittaa lukijan prosessoria
  ja muistia.

## GPI-lukulupa ja GPO-pulssi (3.0.18)

**GPI 1 sallii lukemisen.** FX9600:n tulossa on sisäinen ylösveto: auki oleva tulo on `high`, GPIO-maahan
kytketty `low`. Tuloon ei saa kytkeä +24 V:a.

FX9600:n GPIO-liittimen nastat (Zebra FX Series Integration Guide, taulukko 18, s. 188–189):

| Nasta | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 | 10 | 11 | 12 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Signaali | +24 V | GND | GPO 1 | GPO 2 | GPO 3 | GPO 4 | GND | **GPI 1** | GPI 2 | GPI 3 | GPI 4 | GND |

Lukuluvan kytkin tulee siis nastojen 8 (GPI 1) ja 12 (GND) väliin. Jos kytkin on toisessa tulossa, vaihda
`gpi.read.port` (esim. nasta 9 = `gpi.read.port=2`).

| `gpi.read.state` | Kosketin auki / ei kytkentää | Kosketin kiinni (maahan) |
|---|---|---|
| `high` (oletus) | luetaan | ei lueta |
| `low` | ei lueta | luetaan |

Kun lupaa ei ole, luenta on pysäytetty, mutta tulospalvelun yhteys pysyy auki. Kentässä olleista tunnisteista
lähtee depart normaalisti. Kun lupa palaa, luenta jatkuu itsestään, ja kentässä yhä oleva tunniste on uusi.
Jos tuloa ei voi lukea ohjelman käynnistyessä, lukeminen sallitaan ja lokiin tulee varoitus.

**GPO 1 antaa pulssin, kun uusi tunniste tulee kenttään.** Paikallaan oleva tunniste ei anna uutta pulssia. Sama
tunniste antaa uuden pulssin, kun se on ollut poissa vähintään `tag.depart.timeoutMs` ja edellisestä pulssista on
kulunut `tag.resend.minSec`. Jos uusi tunniste tulee pulssin aikana, pulssi jatkuu: lähtö sammuu
`gpo.tag.pulseMs` viimeisimmän uuden tunnisteen jälkeen.

Tila näkyy lokissa: `grep GPI /apps/ZebraGate.log | tail`, ja STATUS-rivillä `inventory=paused(GPI 1)` ja `gpoPulses`.

## Jos yhteys lukijaan katkeaa

ZebraGate ei käynnistä mitään uudelleen itsestään (oletus `reader.autoRestart=false`). Luenta on päällä
koko ajan, kun yhteys on auki ja GPI sallii lukemisen, myös silloin kun kentässä ei ole tunnisteita.

Jos yhteys lukijaan katkeaa tai luenta pysähtyy:
- ZebraGate sulkee tulospalvelun yhteydet ja hylkää uudet, joten **tulospalvelu ilmoittaa yhteyden
  katkenneen** eikä yhteyden avaaminen onnistu ("Sirit-yhteyden avaaminen ei onnistu").
- Lukijan sovellus-LED palaa **punaisena**, jos LED on otettu käyttöön (`led.onRead` ja admin-salasana).
- Lokiin tulee rivi `READER CONNECTION LOST: <syy>`.

Luenta käynnistetään uudelleen avaamalla yhteys tulospalvelussa: ensimmäinen avausyritys saa ZebraGaten
yrittämään lukijaa kerran (tämä yritys itse hylätään), ja seuraava avaus onnistuu, jos lukija on taas
kunnossa. Jos ei onnistu, käynnistä lukija uudelleen.

Jos ZebraGate itse kaatuu tai sen vahtikoira pysäyttää sen, sitä ei käynnistetä uudelleen: tulospalvelu
ei saa yhteyttä lainkaan. Käynnistä sovellus lukijan web-sivulta tai käynnistä lukija uudelleen.

Asetussivulta tehty asetusmuutos yhdistää lukijaan uudelleen heti (1–2 s katko), koska asetukset otetaan
käyttöön yhdistettäessä. Se on operaattorin oma toimenpide, ei automaattinen. Ohjelman käynnistyessä
ZebraGate yrittää yhdistää lukijaan, kunnes se onnistuu (lukija voi vielä olla käynnistymässä); sillä
välin tulospalvelun yhteydet hylätään.

## Jos verkko katkeaa lukijan ja PC:n väliltä (3.0.20)

Luenta jatkuu, kun `host.ip=127.0.0.1` (oletus 3.0.20:stä alkaen; tarkista, ettei `/apps/ZebraGate.settings` aseta muuta), ja tulospalvelulle menevät depart-tapahtumat säilytetään lukijan muistissa, kunnes PC on
kuitannut ne vastaanotetuiksi. Tapahtumissa on alkuperäinen lukuaika.

- **Yhteys säilyy katkon yli:** odottavat tapahtumat lähtevät samaan yhteyteen, eikä tulospalvelua tarvitse
  käynnistää uudelleen. Jos kaapeli oli irti lukijan päästä, lähetys alkaa heti. Jos katko oli muualla,
  voi kestää jopa pari minuuttia, ennen kuin lukijan TCP-yhteys yrittää uudelleen.
- **Yhteys ei säily** (esim. noin 15 min katko muualla kuin lukijan kaapelissa, tai PC on pudottanut yhteyden):
  ZebraGate ei voi avata yhteyttä PC:lle, vaan tulospalvelun on avattava se uudelleen. Säilytetyt tapahtumat
  lähtevät noin 2 s uuden yhteyden avaamisen jälkeen, ennen uusia tapahtumia.
- Säilytetyt tapahtumat saa vain samasta IP-osoitteesta tuleva tulospalvelu, ei Lukijan asetukset -sivu.
- Sama tapahtuma lähetetään uudelleen vain, jos PC:n kuittaus siitä puuttuu. Kaksoiskappale on mahdollinen vain,
  jos PC sai tapahtuman juuri katkoshetkellä mutta kuittaus ei ehtinyt lukijalle ja yhteys avattiin uudelleen.
- Kun tulospalvelu suljetaan normaalisti verkon toimiessa, sulkemisen jälkeen luettuja tunnisteita ei säilytetä.
- Muisti tyhjenee, jos ZebraGate tai lukija käynnistetään uudelleen.

Lokista: `grep -E "network|kept" /apps/ZebraGate.log | tail`. STATUS-rivillä `undelivered` on odottavien
tapahtumien määrä, `waitedClients` odotettujen tulospalveluyhteyksien määrä ja `keptSent` uudelle yhteydelle
annettujen säilytettyjen tapahtumien määrä.

## Lokit ja vianetsintä

Loki on `/apps/ZebraGate.log` (kierrätetään, 5 × 1 MB). Hyödyllisiä komentoja:

```
grep -E "starting|FATAL" /apps/ZebraGate.log | tail -3          # versio ja käynnistys
grep STATUS /apps/ZebraGate.log | tail -3                        # tila minuutin välein
grep -E "WARNING|ERROR|problem" /apps/ZebraGate.log | tail -20   # ongelmat
grep "Transmit power:" /apps/ZebraGate.log | tail -1             # antennien todelliset tehot
```

STATUS-rivin tärkeimmät kentät:
- `reads`, `arrives` ja `departs`: luvut ja tapahtumat
- `timestamps`: `reader timestamp (UTC)` on oikein
- `maxDelayMs`: suurin viive luvusta käsittelyyn
- `eventClients` ja `commandClients`: avoimet yhteydet
- `reconnects`: lukijaan avatut uudet yhteydet

Tunnetut asiat:
- Tulospalvelu hyväksyy vain kaksinumeroisen yhteystunnuksen. ZebraGate antaa siksi aina tunnuksen
  väliltä 10–99.
- Tulospalvelu odottaa vastausta vain noin 0,5 s. ZebraGate vastaa ensin ja kirjoittaa lokin vasta
  sen jälkeen, joten hitaat vastaukset näkyvät lokissa rivinä `slow reply`.
- FX9600:ssa on vähän vapaata muistia. Lukija ja web-käyttöliittymä kilpailevat samasta prosessorista.

## Kehittäjälle

- Koko ohjelma on tiedostossa `ZebraGate.java`. Lukija ajaa Java 8:aa, joten käännös tehdään
  komennolla `javac --release 8`. Valmiit komentosarjat ovat `jc.bat` (käännös), `ja.bat` (jar) ja
  `j.bat` (ajo).
- **Simulaatio ilman lukijaa**: lisää config-kopioon `sim.tags=0x...,0x...` ja `log.dir=.` ja aja
  `java -jar ZebraGate.jar oma.config`. Simuloidut tunnisteet tulevat ja menevät, joten tulospalvelua
  ja asetussivua voi testata PC:llä.
- Protokollan yksityiskohdat ja versiohistoria ovat tiedostossa `CLAUDE.md`. Testityökalu on
  `tools/sirit_client_emulator.py`.
