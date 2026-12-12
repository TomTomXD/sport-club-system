# Nasazení a provoz

## Lokální Compose

Postup v README sestaví DB, backend i standalone Next.js. Po `cp .env.example .env` nastavte soukromé DB heslo. Žádné skutečné env soubory nejsou verzované ani v Docker build contextu. `NEXT_PUBLIC_API_URL` musí být URL dosažitelná z prohlížeče a je vložena při build; `backend` je pouze hostname vnitřní Docker sítě.

## Prvotní setup a upgrade V1–V4

P1 vyžaduje pro nové převzetí správy soukromý `CLUB_SETUP_TOKEN` pouze v backendu. `.env.example` má prázdnou hodnotu, která setup vypíná. Provozovatel nastaví vlastní náhodný token před startem/restartem backendu; nejde o veřejný build argument, NEXT_PUBLIC proměnnou, URL nebo výchozí účet. Po registraci a doplnění vlastní osoby použije `/setup`. Jediný platný požadavek pod zámkem vytvoří prvního ADMIN a audit. Dokončení se ukládá do DB a opakování blokuje i při stále nastaveném tokenu. Po dokončení lze token z prostředí odstranit a backend restartovat.

V1 se nepřepisuje. V2 zachová účty/hashe/UUID/časy a přidá persons/club/audit/sports; person_id je přechodně nullable. Starý USER či bývalý COACH/PLAYER/PARENT se přihlásí a nejprve doplní vlastní osobu, žádná jména nebo vztahy se negenerují z loginu. Existující ADMIN zůstane a V2 uzavře bootstrap, takže nový token nemůže převzít už spravovanou instalaci. I tento ADMIN dokončí vlastní osobu před správou sportů. V4 při upgradu zakáže všechny dosavadní CHILD účty a zvýší jejich autorizační revizi. Nevytváří jim vymyšlenou osobu ani rodiče. P3 umožní správci ověřit existující identitu, vlastní hráčský profil a aktivního STANDARD rodiče a dítě samostatně aktivovat.

Před upgradem zálohujte databázi a nasazujte odpovídající backend i frontend společně. Po startu ověřte vlastní onboarding, aktuální kontext, dostupnost setupu a ADMIN sporty. Úspěšný výsledek patří do verification, nikoli se neodvozuje z existence návodu. P2 automaticky aplikuje V3 se sedmi novými tabulkami a rozšířením btree_gist. PostgreSQL účet musí smět nainstalovat toto rozšíření; případně jej provozovatel připraví před upgradem. V1/V2 se nepřepisují. Ověřte také zachování osob/sportů, založení sezóny a obou sportovních týmů, offline hráče, intervaly a scoped čtení. P3 aplikuje V4 bez nové tabulky: users.auth_revision a guardian/user guardy. Po upgradu ověřte ADMIN účty/person-link, rodičovské vazby, Moje děti, samostatnou aktivaci CHILD a jeho sportovní čtení. Ztráta posledního aktivního rodiče musí dítě zakázat; regrant nebo povolení rodiče je nesmí automaticky zapnout. Stará session musí zůstat neplatná i po reaktivaci. Posledního povoleného dokončeného STANDARD ADMIN nelze odebrat. Úplná akceptace E1 ani projekt nejsou uzavřené: finance, události, výsledky/statistiky, schránka a komunikace čekají na další balíčky.

## HTTPS produkce

Připravená konfigurace používá [Caddy automatické HTTPS](https://caddyserver.com/docs/automatic-https). Veřejné nasazení této instance zatím neproběhlo; funkční certifikát lze ověřit až s vlastní doménou a dostupným serverem.

1. Připravte Linux server s Docker/Compose v2 a klonem nového repozitáře. DNS A/AAAA pro vlastní doménu musí směřovat na server; povolte veřejné porty 80 a 443.
2. V soukromém `.env` nastavte silné vlastní POSTGRES_PASSWORD, PUBLIC_HOST bez schématu/cesty a ACME_EMAIL. Pro dosud nenastavený klub přidejte vlastní soukromý CLUB_SETUP_TOKEN; bez něj je převzetí vypnuté. Neužívejte sample password. Uchovejte soubor s omezenými oprávněními (`chmod 600 .env`).
3. Spusťte:

```sh
docker compose -f docker-compose.yml -f docker-compose.prod.yml config --quiet
docker compose -f docker-compose.yml -f docker-compose.prod.yml up --build -d --wait
```

Override zabuduje `https://PUBLIC_HOST/api` do frontendu, nastaví přesný CORS origin a Secure cookie. Caddy předává `/api/*` beze změny do Springu (Spring už má `/api`), vše ostatní do Next.js. Backend a frontend host porty zůstávají pouze na loopback; DB nemá host port. Caddy je jediný veřejný vstup. Backend forward headers přijímá z důvěryhodné proxy v Docker síti; neotevírejte jeho port do internetu. TLS data v caddy-data volume uchovejte mezi restarty.

4. Ověřte HTTPS redirect, platnost certifikátu a `/api/actuator/health`. V prohlížeči projděte registraci/login/refresh/logout; cookie musí být HttpOnly, Secure, SameSite=Lax a Path=/api. Chybný CSRF nebo cizí origin musí selhat. Lokální integrační testy nenahrazují tento produkční smoke test.

Samotná registrace poskytuje USER/STANDARD/PENDING. P1–P3 mají setup, sporty, sezóny, týmy, hráče/členství a ověřené účty/role/rodiče s omezeným CHILD loginem. První heslo ADMIN předává soukromě oprávněné osobě, u dítěte ověřenému rodiči; obnovu hesla po ověření poskytuje správce v přístupových účtech. Odůvodnění security změn neobsahují hesla nebo osobní údaje. Předběžný CHILD zákaz finančních a notifikačních cest není funkční finanční agenda; události, výsledky/statistiky, příspěvky, schránka a komunikace ještě implementované nejsou. Tento rozsah není dokončený klubový provoz. Dev ani produkce nemá účet s výchozím heslem. Dokumenty podmínek a soukromí v informačním API jsou pracovní texty skeletonu, před ostrým provozem je doplní provozovatel.

Přihlašovací API počítá požadavky s platným CSRF a vstupem v minutovém okně. Jedna zdrojová adresa má 8 pokusů pro stejný účet a 120 celkem. Po vyčerpání API vrací `429 LOGIN_RATE_LIMITED` s `Retry-After`. Limity platí v paměti jedné instance a resetují se po restartu. Pro více replik nebo omezení pokusů rozdělených mezi zdrojové adresy je potřeba společná ochrana na vstupu.

Backend musí být pro externí klienty dostupný pouze přes důvěryhodnou proxy. Dodaný Caddy odstraňuje klientskou hlavičku `Forwarded` a předává vlastní `X-Forwarded-For`. Při jiné proxy zachovejte stejné hranice důvěry nebo použijte omezení pokusů na proxy.

## Obnova přístupu jediného správce

Po ověření identity správce spustí provozovatel s přístupem k nasazení interaktivní příkaz nad databází správné instance. U běžící sestavy Compose použije backendový kontejner s aktualizovaným JAR a nastavenými databázovými proměnnými.

```sh
docker compose exec backend java -jar /app/app.jar recover-admin-password
```

Příkaz si vyžádá přihlašovací jméno a dvakrát nové heslo se skrytým vstupem. Změnu provede pouze u jediného aktivního správce s dokončeným profilem. Uloží BCrypt hash, zneplatní staré relace a zapíše audit cílového účtu bez označení přihlášeného člena. Příkaz nespouští webový server. Při samostatném spuštění potřebuje stejné `SPRING_DATASOURCE_*` nebo `DB_HOST`, `DB_PORT` a `POSTGRES_*` jako daná instance.

## Aktualizace, záloha a obnova

Před změnou verze zazálohujte DB. Příklad z kořene (dump je soukromý provozní artefakt mimo Git):

```sh
mkdir -p .verification/backups
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > .verification/backups/sport-club.dump
```

Obnovu nejdříve procvičte na samostatné testovací DB/volume. Příklad pro cílovou DB bez provozních dat:

```sh
docker compose exec -T db sh -c 'pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists' < .verification/backups/sport-club.dump
```

Obnova s `--clean` nahrazuje tabulky v cílové DB; nikdy ji nespouštějte nad živými daty bez schváleného obnovovacího postupu. Provozní zálohy kopírujte šifrovaně mimo server a pravidelně ověřujte jejich obnovitelnost. Zahoditelné lokální `.verification` úložiště z příkladu nenahrazuje produkční zálohovací službu.

Po reviewed změně: checkout schváleného commitu/release, rebuild `up --build -d --wait`, ověření health a browser flow. Flyway migrace se aplikují při startu; existující migrace nepřepisujte. Návrat starého image nemusí umět nové DB schéma — změny navrhujte kompatibilně nebo obnovte ověřenou zálohu. Nepoužívejte `down -v` na produkci.

## Release a images

VERSION a release notes mění tým v PR. Ruční Release workflow na main spustí CI a vytvoří tag a release; volba publish_images publikuje backend/frontend právě jednou přes jediný reusable GHCR workflow. Image názvy odvozujeme z nového `github.repository`, nikoli z template/configviz. Frontend veřejnou API URL pro GHCR nastavte jako repository variable NEXT_PUBLIC_API_URL před build; nejde o secret. CI se spouští při push a PR v [novém veřejném repozitáři](https://github.com/Dasky02/sport-club-system/actions/workflows/ci.yml). Release/GHCR workflow dosud nebylo spuštěno; publikování zdrojového repozitáře neznamená nasazení webu nebo vydání images.
