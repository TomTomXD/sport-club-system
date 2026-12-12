# REST kontrakt: implementované P1–P8

**E0 + P1–P8** pokrývá identitu, správu klubu, soutěže, kalendář a účast, výsledky a statistiky, členské příspěvky a týmové konverzace. [Ověření](verification.md) uvádí provedené běhy. [DBML](sport-club.dbml) popisuje databázový model.

## Implementované adresování a autentizace

Všechny cesty jsou relativní k `/api`: `/auth/me` znamená `/api/auth/me`. Browser používá `NEXT_PUBLIC_API_URL=http://localhost:8080/api`; Spring controller mapping nepřidává další servlet prefix.

| Metoda a cesta | Odpověď / chování |
| --- | --- |
| `GET /auth/csrf` | 200 `{token,headerName,parameterName}`; session CSRF, hlavička X-CSRF-TOKEN |
| `POST /auth/register` | `{username,password}` → 201 UserResponse; USER/STANDARD/PENDING, bez přihlášení a dalších vazeb |
| `POST /auth/login` | `{username,password}` → 200 UserResponse, změna session ID |
| `GET /auth/me` | 200 UserResponse aktuálního povoleného STANDARD nebo platného CHILD účtu; jinak 401 |
| `POST /auth/logout` | 200 bez těla; invalidace session a odstranění cookie |
| `GET /info/version` | 200 `{version}` |
| `GET /info/release-notes`, `/info/terms-of-service`, `/info/privacy-policy` | 200 `{content}` |
| `GET /actuator/health` | Minimální veřejný health |

Username má 3–50 znaků, heslo 6–72 znaků a současně nejvýše 72 UTF-8 bajtů. Request neuděluje role, typ účtu ani person ID. P1 UserResponse obsahuje explicitně nullable personId a nikdy hash, legacy_role nebo setup token:

```json
{"id":"00000000-0000-0000-0000-000000000001","username":"clen","role":"USER","accountType":"STANDARD","personId":null,"profileState":"PENDING","createdAt":"2026-10-27T10:00:00Z"}
```

`profileState` je odvozené PENDING/COMPLETE, nikoli DB role. V2 převádí staré role COACH/PLAYER/PARENT na USER a zachovává ADMIN. UUID, BCrypt a časy zůstávají. Dočasně nullable users.person_id dovolí onboarding bez vymyšlených jmen; NOT NULL přijde po pozdějším ověřeném backfillu. Registrace zatím nevytváří Person, účet ji doplní následným vlastním POSTem. P3 připouští pouze povolený CHILD s vlastním hráčským profilem a aktivním schváleným STANDARD rodičem. Deaktivovaný nebo neplatný dětský účet odmítá při loginu i každém požadavku.

## Implementované P1: vlastní osoba, kontext, setup a sporty

| UI / metoda a cesta | Payload a výsledek |
| --- | --- |
| `/profile`: `GET /me/person` | 200 vlastní PersonResponse; 404, pokud osoba zatím není doplněná |
| `/profile`: `POST /me/person` | `{firstName,lastName,birthDate?,email?,phone?}` → 201 PersonResponse; pouze vlastní STANDARD PENDING účet, vytvoření a propojení pod zámkem |
| `GET /me/context` | 200 AccountContext; i PENDING má prázdné capabilities, ownPlayerId=null a prázdné teamContexts/children |
| `/setup`: `GET /club/setup-status` | COMPLETE STANDARD → 200 `{completed,available,clubName}`; PENDING → 403 PROFILE_INCOMPLETE |
| `/setup`: `POST /club/setup` | `{token}` → 200 nový UserResponse s ADMIN; dokončený enabled STANDARD, nakonfigurovaný správný token, nedokončený setup a žádný dosavadní ADMIN |
| `/admin/sports`: `GET /sports?page=0&size=20` | ADMIN → 200 stránka SportResponse. `page >= 0`, `size` 1–100, stabilní řazení podle `code` a `id`. Pokud `page * size` překročí 2 147 483 647, API vrátí 400 s označením pole `page`. |
| `POST /sports` | ADMIN `{code,name}` → 201 SportResponse; active=true |
| `PATCH /sports/{id}` | ADMIN `{name?,active?}` → 200 SportResponse; alespoň jedna změna, kód se nemění |

PersonResponse je `{id,firstName,lastName,birthDate,email,phone}`; poslední tři pole jsou explicitně nullable. Jméno a příjmení jsou povinné, každé nejvýše 100 znaků; birthDate není v budoucnosti, email je volitelný platný text nejvýše 254 znaků a telefon nejvýše 40. Self-service nemá následnou editaci; P2 přidává ADMIN PUT /persons/{id}. P3 ADMIN ověřeně propojí dosud neúplný účet s existující osobou, nikdy nepřepojí použitou identitu. Opakovaný POST po propojení vrací 409 PROFILE_ALREADY_LINKED.

AccountContext neobsahuje budoucí finanční ani událostní oprávnění. P3 vrací ADMIN osm správních schopností; teamContexts vzniká pouze ze skutečných aktuálních vazeb. Příklad ADMIN bez členství nebo vlastních dětí:

```json
{"accountType":"STANDARD","capabilities":["MANAGE_CLUB","MANAGE_SPORTS","MANAGE_SEASONS","MANAGE_TEAMS","MANAGE_PLAYERS","MANAGE_MEMBERSHIPS","MANAGE_ACCOUNTS","MANAGE_GUARDIANS"],"ownPlayerId":null,"teamContexts":[],"children":[]}
```

STANDARD/USER a PENDING dostávají globální capabilities `[]`; dokončení osoby samo klubová práva nezaloží. Server znovu čte aktuální roli, typ a enabled i při staré session. Žádné klientem zaslané capabilities nemají autorizační význam.

`CLUB_SETUP_TOKEN` patří pouze backendu. Prázdná konfigurace znamená available=false a POST 503 SETUP_UNAVAILABLE; chybný token 403 FORBIDDEN, dokončený setup 409 SETUP_ALREADY_COMPLETED. Token jde jen v těle CSRF chráněného POSTu, nikoli v URL, odpovědi, logu, auditu či NEXT_PUBLIC proměnné. V2 s existujícím ADMIN uzavře setup už při migraci; před správou sportů si i tento účet doplní osobu. Nový platný setup atomicky změní roli, dokončení klubu a audit; nesmí uspět dvakrát.

SportResponse je `{id,code,name,active}`. Kód odpovídá `[A-Z][A-Z0-9_]{0,39}`, název je neprázdný a nejvýše 100 znaků. Duplicitní kód vrací 409 DUPLICATE_RESOURCE. Sporty se pouze deaktivují, DELETE ani samostatný GET detail P1 neposkytuje. Seznam vrací všechny aktivní i deaktivované sporty; UI nevymýšlí nepodporované filtrování/sort.

```json
{"items":[],"page":0,"size":20,"totalElements":"0","totalPages":0}
```

P2/P3 níže rozšiřují osoby, hráče, týmy, účty a rodičovské vazby. Finanční a ostatní navazující API ještě neexistují.

## Společná pravidla a rozšíření navazujících kontraktů

- Zachovat JSON + `JSESSIONID`, Axios `withCredentials`, HttpOnly cookie a Secure v HTTPS produkci. Nevzniká JWT, NextAuth ani druhá autorizace v Next.js.
- Před každým POST/PUT/PATCH/DELETE klient získá nový `/auth/csrf` a pošle token v `X-CSRF-TOKEN`; token necacheuje přes login/logout. Změnové požadavky se při timeoutu ani 403 automaticky neopakují.
- Backend před každým čtením/zápisem ověří účet, typ, aktuální vazby, tým, sezónu a stav. UI capabilities pomáhají navigaci, nepředstavují oprávnění poslané klientem.
- Chybějící/neplatná session → 401; zakázaná změna přístupného objektu/CSRF → 403; cizí nepřístupný objekt → obecná 404 bez potvrzení existence. Výpadek není anonymní session.
- DTO používají camelCase, UUID jako řetězce, datum `YYYY-MM-DD`, okamžik ISO 8601 s offsetem/UTC. Sezóny a lokální časy se vyhodnocují v Europe/Prague.
- JSON `bigint`/BigInteger, všechny `version` a `resultsRevision` jsou desetinné **řetězce**, například `"3"`; JavaScript je nesmí převádět přes nepřesný `number`. Java používá typ odpovídající rozsahu DB, TypeScript wire typ `string`.
- Peníze `numeric(14,2)` a decimal statistiky `numeric(20,6)` jsou řetězce bez exponentu, NaN či Infinity; například `"400.00"`, `"12.500000"`. `integerValue` pro PostgreSQL bigint je také řetězec. Skóre a pořadová čísla typu integer mohou být JSON čísla v rozsahu DB.
- Backend ověří přesnost a meze, nic tiše nezaokrouhlí. Prázdná statistika není nula. Finanční zůstatky, agregace a oficiální pořadí vypočítá server.

### Seznamy a souběh

`GET` seznamy používají výchozí hodnoty `page=0` a `size=20`. Stránka musí být nezáporná a velikost musí být mezi 1 a 100 včetně. Neplatný parametr vrátí HTTP 400 s kódem `VALIDATION_ERROR` a názvem pole `page` nebo `size` v `fieldErrors`. Filtry a sort mají whitelist. Řazení doplňuje stabilní ID. `items` i celkové počty jsou autorizované již v dotazu.

```json
{"items":[],"page":0,"size":20,"totalElements":"0","totalPages":0}
```

Mutace verzovaného agregátu posílá jeho očekávanou `version`; odpověď vrátí novou. DBML má verzi u events, event_participants, matches, competition_seasons, match_formats, statistic_definitions a fee_assessments. Výsledková revize vlastní optimistic version nemá: její změny kontrolují `matches.version`. U tabulek bez sloupce version se verze nevymýšlí; použije se společný zámek klubu a kontrola stavu. Další optimistic sloupce by vyžadovaly výslovnou migraci.

### Chybová odpověď

P1 zachovává `timestamp`, `code`, `message` a volitelné `details: string` a přidává volitelné strukturované `fieldErrors`; původní klient nemusí parsovat text details. Zprávy jsou bezpečné, bez SQL, stack trace, `rejectedValue`, hesel, tokenů, cookies a cizích osobních údajů.

```json
{
  "timestamp":"2026-10-27T10:00:00Z",
  "code":"VALIDATION_ERROR",
  "message":"Zkontrolujte vyplněné údaje.",
  "details":"Některá pole nejsou platná.",
  "fieldErrors":[{"field":"birthDate","code":"INVALID_VALUE","message":"Datum narození nesmí být v budoucnosti."}]
}
```

P1–P3 používají PROFILE_ALREADY_LINKED, DUPLICATE_RESOURCE, SETUP_ALREADY_COMPLETED, MEMBERSHIP_OVERLAP, CONFIGURATION_LOCKED, STATE_CONFLICT, CHILD_ACTIVATION_CONFLICT a LAST_ADMIN_REQUIRED; ostatní doménové 409 kódy v tabulce jsou plánované. Obecný CONFLICT zůstává pro kompatibilitu a neznamená vždy obsazené jméno. P1 dále vrací 403 PROFILE_INCOMPLETE a 503 SETUP_UNAVAILABLE pro vypnutý setup.

| HTTP 409 code | Význam / reakce UI |
| --- | --- |
| `OPTIMISTIC_LOCK_CONFLICT` | Zastaralá verze; zachovat rozepsaná data a nabídnout nové načtení |
| `DUPLICATE_RESOURCE` | Duplicitní jméno/kód či jedinečná dvojice; případné fieldErrors |
| `PROFILE_ALREADY_LINKED` | Účet/osoba/profil již propojen; žádné automatické připojení jiné identity |
| `MEMBERSHIP_OVERLAP` | Překryv stejného hráče/trenéra a sezónního týmu |
| `HISTORY_CONFLICT` | Změna by zneplatnila historickou nebo nevyřešenou budoucí účast |
| `CONFIGURATION_LOCKED` | Použitý formát, pravidla či význam statistiky nelze přepsat |
| `RESULT_BASE_CONFLICT` | Oprava nenavazuje na aktuální finální výsledkovou revizi |
| `PAYMENT_ID_CONFLICT` | Stejné UUID úhrady použité pro jiný obchodní payload |
| `PAYMENT_EXCEEDS_BALANCE` | Úhrada by překročila aktuální zůstatek |
| `SETUP_ALREADY_COMPLETED` | Jednorázové převzetí správy již proběhlo |
| `LAST_ADMIN_REQUIRED` | Změna by odstranila posledního enabled STANDARD ADMIN s dokončenou osobou |
| `CHILD_ACTIVATION_CONFLICT`, `STATE_CONFLICT` | Chybí aktuální podmínka aktivace, případně jiný nepovolený přechod stavu |

Neplatný vstup/typ/rozsah → 400 `VALIDATION_ERROR` nebo `BAD_REQUEST`; nepovolená činnost → 403 `FORBIDDEN`. Kódy konfliktů ani jejich detaily nesmějí předcházet kontrole přístupu.

## Implementovaný kontext P3

Dokončený STANDARD ADMIN má osm správních capabilities výše. USER a CHILD nemají globální správní schopnosti. ownPlayerId se odvozuje ze stejné osoby i bez aktuálního členství. teamContexts je union dnešního vlastního hráčského, trenérského a schváleného dětského členství bez duplicit, každý `{teamSeasonId,capabilities:["READ_TEAM"]}`. ADMIN není automaticky trenérem všech týmů.

STANDARD children obsahuje jen vlastní neodvolané vazby `{playerId,displayName,capabilities:["READ_CHILD"]}`, nezávisle na účtu nebo aktuálním členství dítěte. CHILD má children `[]` a týmové kontexty pouze vlastního hráče; nikdy trenérské nebo rodičovské. PENDING má stále null/[] a jen povolený vlastní onboarding. READ_OWN_FEES, event/message capabilities ještě neexistují. Nullable users.person_id zůstává přechodně kvůli skutečným neúplným účtům; NOT NULL vyžaduje pozdější ověřený backfill a samostatnou migraci.

## Implementované P2: sezóny, týmy, osoby a členství

Čtení vyžaduje dokončený enabled účet s povoleným rozsahem; P3 povoluje CHILD pouze vlastní sportovní čtení. Všechny změny a soukromé seznamy vyžadují STANDARD ADMIN. Žádné DELETE. PageResponse je vždy `{items,page,size,totalElements:string,totalPages:number}`, page od 0, size 20, max 100. Seznamy mají stabilní řazení a stejně omezené counts jako items.

| Metoda/cesta | Payload, výsledek a hranice |
| --- | --- |
| ADMIN GET/POST `/seasons`; PATCH `/seasons/{id}` | POST `{name,startsOn,endsOn}`, PATCH změněná pole; response `{id,name,startsOn,endsOn,archived}`. Název 1–100 unikátní, interval platný. Použité hranice se nemění. |
| ADMIN POST `/seasons/{id}/archive` | `{}` → 200 SeasonResponse, opakování bezpečně zachová archivaci. Archivovaná sezóna nepovoluje běžné změny. |
| ADMIN GET `/seasons/{id}/archive-blockers` | Stránka `{id,title,type,status,startsAt}` s koncepty a zveřejněnými akcemi sezóny. Pokud některá zůstává otevřená, archivace vrátí `409 SEASON_HAS_OPEN_EVENTS`. |
| ADMIN GET/POST `/teams`; PATCH `/teams/{id}` | GET filtr sportId; POST `{sportId,name,isClubTeam}`, PATCH změněná pole. Response navíc id/sportName. Nový sport musí být aktivní, název 1–120; po prvním TeamSeason sport/typ neměnné. Základní rename nemění sezónní displayName. |
| GET `/team-seasons?seasonId&sportId`; GET `/team-seasons/{id}` | ADMIN všechny, ostatní pouze dnešní vlastní/trenérské vztahy nebo členství schválených dětí k přesnému team_season. Bez vztahu seznam 403; cizí detail 404. |
| ADMIN POST `/team-seasons`; PATCH `/team-seasons/{id}` | POST `{teamId,seasonId,displayName}` → 201, PATCH `{displayName}` → 200. Jedinečná dvojice, otevřená sezóna a aktivní sport; identity neměnné. |
| ADMIN GET `/team-seasons/{id}/rollover-options?on=YYYY-MM-DD` | Náhled klubové soupisky `{sourceOn,players,coaches}` k vybranému dni. Bez `on` se použije poslední den zdrojové sezóny. Nabízí hráče a právě způsobilé trenérské účty se členstvím v tento den. Povolí i archivovaný zdroj. |
| ADMIN POST `/team-seasons/{id}/rollover` | `{seasonId,sourceOn,displayName,playerIds,coachUserIds}` → 201 s novým TeamSeasonResponse. Cílová otevřená sezóna začíná nejdřív v den konce zdrojové sezóny. Seznamy vyžadují různé způsobilé identifikátory z náhledu a mohou být prázdné. V jedné transakci vytvoří sezónní tým a vybraná členství od začátku cílové sezóny do jejího konce. Opakování do stejné sezóny vrací 409. |
| GET `/team-seasons/{id}/players?on=YYYY-MM-DD` | Minimální roster `{playerId,firstName,lastName,membershipId,validFrom,validTo}`. Žádné personId, kontakty či datum narození ani pro ADMIN. on výchozí dnešek Europe/Prague, jiné datum jen ADMIN. |
| ADMIN GET/POST `/persons`; GET/PUT `/persons/{id}` | P1 PersonRequest/Response. PUT nahrazuje všechna osobní pole; datum narození nelze vymazat u osoby s hráčem. Identity se nepřepojují. |
| ADMIN GET/POST `/players` | Response seznamu/vytvoření `{id,personId,firstName,lastName,birthDate}`. POST právě jedna varianta `{personId}` nebo `{person:{firstName,lastName,birthDate,email?,phone?}}`; druhá atomicky založí osobu i hráče. DOB povinné, nebudoucí; jedna osoba nejvýše jeden profil. Žádný povinný účet nebo rodič. |
| GET `/players/{id}` | Pouze `{id,firstName,lastName}`. ADMIN, vlastní profil přes osobu, schválený STANDARD rodič nebo aktuální trenér stejného aktuálního hráčského týmu; ostatní 404. |
| GET `/players/{id}/memberships` | Page `{membershipId,teamSeasonId,displayName,seasonName,sportName,validFrom,validTo}`. ADMIN/vlastní hráč/schválený rodič celá oprávněná hráčova historie; trenér jen jeho aktuálně svěřené team_seasons. |
| ADMIN GET/POST `/team-seasons/{id}/player-memberships` | POST `{playerId,validFrom,validTo}` → 201 `{id,teamSeasonId,playerId,firstName,lastName,validFrom,validTo}`; GET stránka stejných DTO. |
| ADMIN GET/POST `/team-seasons/{id}/coach-memberships` | POST `{coachUserId,validFrom,validTo}` → 201 `{id,teamSeasonId,coachUserId,username,firstName,lastName,validFrom,validTo}`; GET stránka. Trenér musí být enabled STANDARD s osobou; ADMIN může vybrat sebe. |
| ADMIN PATCH `/player-memberships/{id}`, `/coach-memberships/{id}` | Úplný interval `{validFrom,validTo}` včetně explicitního null konce; dvojice a ID se nemění. |
| ADMIN GET `/admin/coach-candidates` | Page `{id,username,firstName,lastName}` jen způsobilých účtů, žádné heslo nebo správa rolí. |

TeamSeasonResponse je `{id,teamId,seasonId,sportId,sportName,teamName,displayName,isClubTeam,seasonName,startsOn,endsOn,archived}`. Vlastní i externí týmy sdílejí API, soupeř však nemá interní členství. Intervaly jsou `[validFrom,validTo)`, NULL končí sezónou. Musí celé ležet v sezóně, stejná dvojice se nesmí překrývat; sousední intervaly a souběh v jiném týmu jsou dovolené. Archivace uchová read při existujícím vztahu a zamkne změny. Změna členství, která by zneplatnila aktivní účast v budoucí publikované akci, vrátí `409 EVENT_MEMBERSHIP_CONFLICT`. Správce může nejdříve hráče z dotčené akce vyřadit.

Členství PATCH je výslovná výjimka z partial PATCH: oba datumové klíče jsou povinné, aby vymazání konce bylo záměrné. Seasons/teams partial PATCH rozlišuje absent a explicitní null; null se odmítne a mění se pouze zaslaná pole. Tabulky P2 nemají optimistic version; souběh řeší klubový zámek, stav a DB constraints. Všechna data/oprávnění jedné operace používají stejný kalendářní den.

Frontend `/admin`, `/admin/seasons`, `/admin/teams`, `/admin/players` a `/admin/teams/[teamSeasonId]` spravuje skutečná data; `/teams`, `/teams/[teamSeasonId]` a `/players/[playerId]` mají pouze povolené čtení. NonADMIN historie soupisek starých team_seasons není P2 oprávnění; vlastní členská historie zůstává přístupná. Rozšíření o historické výsledkové pohledy přijde s P5/P6.

## Implementované P3: účty, rodiče a CHILD

Všechny cesty v této tabulce kromě GET `/me/children` a GET `/me/children/{playerId}` vyžadují aktuální STANDARD ADMIN s dokončenou osobou; každý zápis je CSRF chráněný. AccountResponse je `{id,username,role,accountType,enabled,personId,profileState,firstName,lastName,createdAt}`. PersonId a jméno/příjmení mohou být null u starého neúplného účtu. Hash, heslo, legacyRole a authRevision se nikdy nevracejí.

| Metoda/cesta | Payload, výsledek a podmínky |
| --- | --- |
| GET `/admin/users`, GET `/admin/users/{id}` | Page AccountResponse nebo detail; žádná hesla ani libovolné přepínání cílové osoby |
| POST `/admin/users` | `{personId,username,password,accountType}` → 201 AccountResponse. Existující ověřená osoba bez účtu, username 3–50, heslo 6–72 znaků a nejvýše 72 UTF-8 bajtů. Vždy USER; STANDARD enabled=true, CHILD enabled=false s vlastním hráčským profilem. |
| POST `/admin/users/{id}/person-link` | `{personId,reason}` → 200 AccountResponse. Jen dosud personId=null a osoba bez jiného účtu; zachová UUID, hash a createdAt. Žádné automatické matching jmen nebo přepojení existující identity. |
| POST `/admin/users/{id}/person-link-request/decline` | `{reason}` → 200 AccountResponse. Zamítne otevřenou žádost. Pole `personLinkRequestState` ve správním výpisu a detailu má `REQUESTED`, `DECLINED` nebo `null`. |
| PATCH `/admin/users/{id}/role` | `{role,reason}` → 200; ADMIN jen STANDARD, jeho správní činnosti vyžadují dokončenou osobu; CHILD vždy USER |
| PATCH `/admin/users/{id}/account-type` | `{accountType,reason}` → 200. STANDARD→CHILD vyžaduje vlastní hráče/DOB a žádné ADMIN, žádné historické trenérství ani aktivní vazby jako zástupce; výsledek je disabled. CHILD→STANDARD také zůstane disabled do výslovného povolení. |
| PATCH `/admin/users/{id}/enabled` | `{enabled,reason}` → 200. CHILD enabled=true se zde odmítá; použije se activate. Deaktivace posledního rodiče automaticky zakáže závislé CHILD. |
| POST `/admin/users/{id}/activate` | `{reason}` → 200. Jen CHILD s vlastním hráčem a alespoň jednou neodvolanou vazbou na enabled STANDARD rodičovský účet; jinak 409 CHILD_ACTIVATION_CONFLICT |
| POST `/admin/users/{id}/password-reset` | `{newPassword,reason}` → 204 po externím ověření identity správcem. Heslo se uloží jako BCrypt hash, staré relace přestanou platit. Stav, role, osoba i pravidla aktivace zůstávají zachované. |
| GET `/players/{playerId}/guardians` | Page GuardianResponse včetně odvolaných vazeb |
| PUT `/players/{playerId}/guardians/{guardianPersonId}` | `{reason}` → 200 GuardianResponse. Výslovné ověření správcem. Již aktivní grant zachová první čas, regrant odvolané vazby aktualizuje grantedBy/grantedAt a vyčistí revokedAt. |
| POST `/players/{playerId}/guardians/{guardianPersonId}/revoke` | `{reason}` → 200 GuardianResponse. Opakování zachová první revokedAt; audit složeného klíče. Poslední kvalifikovaný rodič zakáže CHILD a odvolá dosavadní sessions. |
| GET `/me/children` | Jen dokončený STANDARD: Page ChildResponse přes person session, bez vazeb prázdná stránka 200. ADMIN zde nemá automaticky všechny děti. CHILD 403. |
| GET `/me/children/{playerId}` | ChildResponse jen vlastní schválené dítě, cizí 404; žádný klientský guardianId scope |

Reason je u person-link, změn role/typu/přístupu, aktivace a guardian grant/revoke povinné neprázdné odůvodnění 1–500 znaků, ukládané do soukromého auditu; nevkládají se do něj hesla ani osobní údaje. GuardianResponse je `{guardianPersonId,playerId,firstName,lastName,grantedBy,grantedAt,revokedAt}`, bez vymyšleného guardianLinkId. ChildResponse je pouze `{playerId,displayName,firstName,lastName}`, bez data narození, kontaktů nebo finančních souhrnů.

Zástupcem může být evidovaná osoba bez účtu, její vazba však nestačí k přístupu ani CHILD aktivaci. Nesmí jít o osobu dítěte samotného, CHILD účet nebo cyklický řetězec rodičovských vazeb. Rodičovské a trenérské vazby se z CHILD nikdy neodvozují ani při chybném uloženém vztahu. Parent čte vlastní schválený základní profil a celou členskou historii. Tým a soupisku čte při dnešním členství dítěte v přesném team_season. Stejný SQL scope omezuje počty. Obnovu hesla provádí správce po ověření identity člena. Postup pro jediného správce je v [provozní příručce](deployment.md#obnova-přístupu-jediného-správce).

Posledního enabled STANDARD COMPLETE ADMIN nelze demotovat, zakázat ani konvertovat (409 LAST_ADMIN_REQUIRED). V4 přidává neveřejné users.auth_revision a bezpečnostní guardy bez nové tabulky; V1–V3 se nemění. Původní unsupported CHILD řádky jsou při upgradu zakázány bez vytváření falešných osob/vztahů. Bezpečnostní změna nebo automatické zablokování dítěte zvýší revizi; session se při dalším requestu porovná s původním login snapshotem. Stará cookie zůstane neplatná i po reaktivaci. Vlastní P1 onboarding/setup výslovně obnoví jen očekávanou právě vzniklou revizi; nepřevezmou pozdější souběžnou správní změnu.

Child login a každý další request ověří enabled, USER/CHILD, vlastní hráče a aktuálně aktivního rodiče. Ztráta jedné z více kvalifikovaných vazeb dítě neblokuje; ztráta poslední ano. Regrant ani opětovné povolení rodiče dítě automaticky nezapnou: vždy je nutná samostatná ADMIN aktivace. Sportovní profil, členství a historie se nemažou. První heslo se předává soukromě mimo veřejný projekt; server jej nevrací a frontend jej maže při odeslání i po chybě, bez storage/URL.

STANDARD účet může před založením vlastního profilu požádat o ověřené propojení přes `POST /me/person-link-request` s prázdným tělem. `GET /me/person-link-request` vrací `{linked,requestState}` a `DELETE /me/person-link-request` stahuje otevřenou žádost. Žádost neobsahuje hledanou osobu a neposkytuje klubová oprávnění. Správce ověří identitu mimo API a použije stávající endpoint `person-link`. Během čekání vrací `POST /me/person` `409 PERSON_LINK_REQUEST_PENDING`. Pokud už člen dříve založil samostatný profil, žádost vrátí `409 PROFILE_ALREADY_LINKED` s odkazem na ověření správcem.

CHILD allowlist dovoluje implementované vlastní a scoped sportovní GET, zápis vlastní dostupnosti, vlastní sportovní schránku a označení doručení jako přečteného. Zachovává veřejné informace a auth operace. Mutace osoby, správní operace, rodičovské a finanční endpointy včetně součtů a exportů jsou zakázané.

Frontend `/admin/accounts`, `/admin/players/[playerId]/guardians`, `/my-children` a `/my-children/[playerId]` používá skutečné API. Dětská navigace nabízí vlastní profil/sportovní čtení; osobní údaje jsou pouze ke čtení, datum narození a role se samoobslužně nemění. Finance ani rodičovské/správní stránky nenabízí.

## P5 — události, účast a sportovní oznámení

Veřejný prefix API je `/api`. Změnové operace vyžadují session a CSRF. Všechny verze jsou řetězce. Neaktuální verze vrací `409 OPTIMISTIC_LOCK_CONFLICT`. Seznamy používají `{items,page,size,totalElements,totalPages}`.

| UI | Implementované API |
| --- | --- |
| `/calendar`, `/events/[eventId]` | `GET /events?teamSeasonId&from&to&type&page&size`, `GET /events/{id}`. Interval se překrývá s dobou akce, horní mez je exkluzivní. Časy jsou ISO 8601 s offsetem. |
| `/calendar/new` | `GET /events/options` pro STANDARD. `POST /events` přijímá `{seasonId,type,teamSeasonIds,schedule,match}` a vrací 201 s detailem. |
| Úprava a životní cyklus | `PATCH /events/{id} {version,schedule}`, `POST .../publish`, `.../cancel`, `.../complete` s `{version}`. `DELETE /events/{id} {version}` zahodí výhradně koncept a vrací 204. |
| Neodehraná akce | `POST /events/{id}/cancel {version,reason?}`. Od plánovaného začátku vyžaduje důvod (`409 EVENT_CANCELLATION_REASON_REQUIRED`) a odmítne akci s přítomností, nastoupením nebo uloženou výsledkovou revizí (`409 EVENT_HAS_RECORDED_PROGRESS`). Zrušení zachová historii, zapíše audit a rozešle oznámení. |
| Dostupnost | `PUT /events/{id}/participants/{playerId}/availability {version,availability,availabilityComment,reason?}`. Hodnoty UNKNOWN/AVAILABLE/UNAVAILABLE. |
| Nominace | `PUT /events/{id}/nomination {version,entries:[{playerId,version,nomination}]}`, `POST .../nomination/publish {version}`. NOT_SELECTED/SELECTED/RESERVE. |
| Docházka | `PUT /events/{id}/participants/{playerId}/attendance {version,attendance,attendanceComment,played,reason?}`. PRESENT/ABSENT/EXCUSED/LATE, played jen MATCH. |
| Účastníci | `GET /events/{id}/eligible-participants?teamSeasonId`, `POST .../participants {version,teamSeasonId,playerId}`, `POST .../participants/{playerId}/withdraw` a `.../restore {version,reason}`. |
| Hráč na obou soupiskách | Správce zápasu před zveřejněním načte `GET /events/{id}/participant-side-choices`. Položky mají `{playerId,name,teamSeasonIds}`. Při zveřejnění doplní do těla `participantSides:[{playerId,teamSeasonId}]` pro všechny nabídnuté hráče. Chybějící volba vrací `409 MATCH_PARTICIPANT_SIDE_REQUIRED`. |
| `/notifications` | `GET /notifications?page&size`, `GET /notifications/unread-count`, `GET /notifications/{id}`, `POST /notifications/{id}/read` → 204. |

`schedule` obsahuje `title,description,startsAt,endsAt,location,availabilityDeadline`. `match` je pro MATCH povinný a obsahuje `homeTeamSeasonId,awayTeamSeasonId,matchFormatId,competitionSeasonId`. Pro přátelský zápas je ročník null. Sezóna, typ a strany jsou po vytvoření pevné. Detaily vracejí `{event,teams,match,participants}` a pro zápas odvozené názvy stran, formátu a soutěže. Pro trénink a klubovou akci je třeba alespoň jeden klubový tým.

U zápasu backend odvodí `teamSeasonIds` z klubových stran. U soutěžního zápasu odvodí také `match.matchFormatId` z `competitionSeasonId`. Klient může odvozená pole vynechat. Dříve povinné hodnoty lze dál poslat, pokud odpovídají údajům odvozeným serverem. U přátelského zápasu zůstává `match.matchFormatId` povinný. Oprávnění trenéra se ověřuje pro všechny klubové strany. Zápas dvou externích týmů může založit správce.

Kalendář vrací ADMIN všechny akce, trenérovi akce aktuálně svěřených týmů a hráči nebo STANDARD rodiči zveřejněné akce s vlastní nebo schválenou účastí. Editaci akce a publikaci nominace provádí ADMIN nebo trenér všech jejích klubových týmů. Trenér vidí a zapisuje docházku v rámci svého svěřeného týmu. Dostupnost do uzávěrky zapisuje hráč nebo oprávněný rodič. Výjimka po uzávěrce a oprava docházky dokončené akce vyžadují ADMIN, důvod a audit.

Data dostupnosti, návrhu nominace, zveřejněné nominace a docházky jsou samostatná. Hráč a rodič až do dalšího zveřejnění vidí poslední zveřejněnou hodnotu. Nezapsaná hodnota je null. Nastoupení vyžaduje u hodnoty true přítomnost nebo pozdní příchod. Účast se při publikaci založí podle soupisky platné v den akce. Všechny dny a hranice sezóny používají Europe/Prague.

Při běžném výsledku se zveřejněnou nominací je docházka povinná pro aktivní hráče `SELECTED`. Náhradník a ostatní hráči se zapisují podle skutečnosti. Jakmile trenér zapíše `PRESENT` nebo `LATE`, musí vyplnit i `played`. Bez zveřejněné nominace zůstává povinná docházka všech aktivních účastníků. K publikovanému zápasu lze do potvrzení výsledku doplnit chybějícího hráče s členstvím platným v den akce a jeho skutečnou účast zapsat standardním způsobem.

Příjemce schránky se bere ze session. Oznámení, doručení a změna jsou v jedné transakci. Oznámení obsahuje typ, název a odkaz na akci. Deduplikační klíč je odvozen od verze události a typu. Počty, detaily i přečtení filtrují příjemce a přístup k akci. Opakované přečtení zachová první `readAt`. Finanční typy jsou vyhrazené pro P7.

## P4 — formáty zápasu

P4 poskytuje `/admin/match-formats` nad Flyway V5. Navazující soutěžní konfiguraci realizuje V6 a rozhraní níže. Výsledky lokálních kontrol uvádí [ověření](verification.md).

| Metoda a cesta | Kontrakt |
| --- | --- |
| `GET /match-formats?page=0&size=20&sportId=UUID` | ADMIN stránka; volitelný sport omezuje items i count. Stabilní řazení name/id. |
| `GET /match-formats/{id}` | ADMIN detail včetně configuration, řetězcové version a nullable lockedAt. |
| `POST /match-formats` | ADMIN + CSRF; `{sportId,name,configuration}`. Aktivní sport, odpověď 201 s verzí `"0"`. |
| `PUT /match-formats/{id}` | ADMIN + CSRF; úplný `{version,name,configuration}`. Neměnný sport, stará verze → 409 OPTIMISTIC_LOCK_CONFLICT. |

Configuration obsahuje scoreMode (SUM_SCORE/WON_PARTS), allowDraw, periodsRequired, periodLabel, nullable regulationPeriodCount a winsRequired, allowOvertime, allowShootout, shootoutWinnerBonus, friendlyForfeitLoserScore, friendlyForfeitWinnerScore. Ostatní pole jsou povinná. Čísla mají rozsah PostgreSQL integer; počty jsou kladné, skóre/bonus nezáporné, vítěz kontumace má vyšší skóre. Bez nájezdů je bonus 0. SUM_SCORE nepřijímá winsRequired. WON_PARTS vyžaduje povinné části a winsRequired, bez remízy/prodloužení/nájezdů/pevného počtu částí.

LockedAt nastaví až budoucí výsledkový průchod; klient jej nemění. Použitý formát dovolí jen přejmenování se stejnou konfigurací, jinak 409 CONFIGURATION_LOCKED. UI uchová rozepsané hodnoty a nabízí výslovné zahození a nové načtení. Správní navigace používá existující MANAGE_CLUB; backend samostatně vyžaduje aktuálního dokončeného enabled STANDARD ADMIN. USER, trenér bez ADMIN, rodič, CHILD a PENDING přístup nemají. Mutace berou klubový zámek před fresh auth a auditují ve stejné transakci. Delete endpoint ani výpočet výsledků zatím není.

## P4 — soutěže, ročníky a přihlášky

UI `/admin/competitions` vytváří a přejmenovává soutěže a zakládá celé ročníky. `/admin/competitions/{competitionSeasonId}` spravuje pravidla a přihlášky. Všechny následující endpointy vyžadují aktuálního dokončeného enabled STANDARD ADMIN, mutace také CSRF, klubový write lock a transakční audit. Čtení používá klubový read lock; USER/trenér/rodič bez ADMIN, CHILD a PENDING tento správní obsah ani counts nedostanou.

| Metoda a cesta | Skutečný kontrakt |
| --- | --- |
| `GET /competitions?page=0&size=20&sportId=UUID` | Stránka `{items,page,size,totalElements,totalPages}`, items `{id,sportId,sportName,name}`; stabilní name/id. |
| `GET /competitions/{id}` | Stejný detail soutěže. |
| `POST /competitions` | `{sportId,name}` → 201; aktivní sport, name 1–160 znaků. Sport/identita se nemění. |
| `PUT /competitions/{id}` | `{name}` → 200; pouze přejmenování, nikoli změna sportu. |
| `GET /competition-seasons?page=0&size=20&sportId=UUID&competitionId=UUID&seasonId=UUID` | Volitelné filtry omezují items i counts. Items jsou SeasonSummary, řazení soutěž/sezóna od nejnovější/id. |
| `GET /competition-seasons/{id}` | `{season:SeasonSummary,configuration}`. |
| `POST /competition-seasons` | `{competitionId,seasonId,matchFormatId,configuration}` → 201; atomické vytvoření úplné konfigurace. Aktivní sport, otevřená sezóna, formát stejného sportu a jedinečná dvojice soutěž/sezóna. |
| `PUT /competition-seasons/{id}` | `{version,matchFormatId?,configuration}` → 200. Otevřený nepoužitý ročník může v jedné transakci změnit formát stejného sportu, pravidla a nastavení H2H. Při vynechání formátu se použije stávající. Identita, soutěž a sezóna ročníku se nemění. |
| `GET /competition-seasons/{id}/point-rules`, `/forfeit-rules`, `/ranking-criteria` | Oprávněný přímý read příslušné omezené kolekce; mutace pravidel probíhá výhradně atomickým PUT ročníku. |
| `GET /competition-seasons/{id}/entries?page=0&size=20` | Stránka `{teamSeasonId,displayName,isClubTeam}` se shodným count scope, historickými sezónními názvy, řazení displayName/id. |
| `POST /competition-seasons/{id}/entries` | `{version,teamSeasonId}` → 200 SeasonSummary s novou verzí; tým stejného sportu i sezóny, klubový nebo externí; duplicita → 409 DUPLICATE_RESOURCE. |
| `DELETE /competition-seasons/{id}/entries/{teamSeasonId}` | JSON `{version}` → 200 SeasonSummary; odebrání pouze nepoužitého otevřeného ročníku, chybějící přihláška → 404. |

SeasonSummary obsahuje `id,competitionId,competitionName,seasonId,seasonName,sportId,sportName,matchFormatId,matchFormatName,version,resultsRevision,lockedAt,archived`. Version, resultsRevision i totalElements jsou přesné řetězce. Mutace pravidel i přihlášek zvyšují tutéž version; stará verze → 409 OPTIMISTIC_LOCK_CONFLICT. Neplatná/nekanonická nebo přetékající verze → 400 VALIDATION_ERROR. Klient nemůže zapisovat resultsRevision, lockedAt ani identitu přes obecné DTO. První část/výsledek nastaví lockedAt až v P5/P6; P4 poskytuje a ověřuje ochranu použitých dat.

Configuration obsahuje `headToHeadMissingPolicy` (REQUIRE_COMPLETE/PLAYED_ONLY), kladné `headToHeadMeetingsPerPair`, boolean `restartHeadToHeadOnSubgroup`, `pointRules` (2–100), obě `forfeitRules` a `rankingCriteria` (1–10). Každé pointRule má `outcome` WIN/DRAW/LOSS, `ending` REGULATION/OVERTIME/SHOOTOUT, nullable inkluzivní `ownScoreMin,ownScoreMax,opponentScoreMin,opponentScoreMax` a nezáporné `points`; nullable hranice je neomezená. Čísla jsou PostgreSQL integer, priority a počty kladné. Ukončení musí povolit formát; DRAW je možné jen podle allowDraw a nikdy pro nájezdy. Pravidla pro stejné outcome/ending se nesmějí překrývat. Server vyžaduje úplné pokrytí povolených konečných skóre (0 až integer max): u WON_PARTS končí vítěz na winsRequired a poražený pod ním; u nájezdů je rozdíl konfigurovaný bonus, při nulovém bonusu je možné stejné skóre i s WIN/LOSS. Chybná nebo neúplná konfigurace → 400 VALIDATION_ERROR, bez částečného zápisu.

ForfeitRule má `decision` FORFEIT_HOME/FORFEIT_AWAY a `homeScore,awayScore,homePoints,awayPoints`; každé rozhodnutí právě jednou, nezáporná čísla a správný vítěz. Bodování kontumace není běžná prohra. RankingCriterion má souvislou `priority` od 1, jedinečnou `metric` z DBML a `direction` ASC/DESC; HEAD_TO_HEAD metriky tvoří souvislý blok, PART_SCORE metriky vyžadují povinné části. UI podporuje přidání/odebrání bodovacích pravidel, hranice skóre, obě kontumace i přesuny kritérií a jejich směr. Konfigurace je datová, žádné SQL nebo sportovní skripty.

Archivace a lockedAt odmítají změny formátu, pravidel, H2H politiky a přihlášek s 409 CONFIGURATION_LOCKED; čtení zůstává. Změna dosud nepoužitého sdíleného formátu musí zachovat platnost všech připojených ročníků, jinak stejný konflikt; archivovaný/použitý ročník blokuje změnu pravidel formátu. Změna hranic sezóny se odmítne i tehdy, má-li zatím pouze ročník a žádný tým. Při 409 UI zachová rozepsaná data a nabídne výslovné zahození a reload; nepokouší se mutaci automaticky opakovat. Audit přihlášky ukládá oba klíče vazby.

## P6 — výsledkové revize zápasů

Rozhraní je vidět v detailu zápasu `/events/[eventId]` a ve Swaggeru. Identitou zápasu je `matches.event_id`. Následující podcesty jsou relativní k `/matches/{eventId}/result-revisions`.

| Metoda a podcesta | Vstup a účinek |
| --- | --- |
| GET | Výchozí stránka `page=0&size=20`. Vrací `{matchVersion,latestFinalRevisionId,canEdit,canAnnul,requiresCorrectionReason,format,draft,active,history,statisticOptions}`. Stránka historie obsahuje jen konečné revize. |
| PUT `/draft` | `{matchVersion,supersedesRevisionId,correctionReason,result,statistics?}`. Vytvoří nebo přepíše jediný návrh a zachytí pravidla, podle kterých byl ověřen. |
| POST `/{revisionId}/confirm` | `{matchVersion}`. Ověří pravidla a účast, potvrdí návrh a atomicky přepne aktivní výsledek. |
| DELETE `/{revisionId}` | `{matchVersion}` v JSON těle. Zahodí návrh. Případný zámek ze starší potvrzené revize trvá. |
| POST `/annul` | `{matchVersion,supersedesRevisionId,correctionReason}`. Vyžaduje aktivní revizi a žádný otevřený návrh. Přidá konečnou revizi bez skóre a smaže aktivní odkaz. |

Mutace vracejí `200` s aktualizovaným stavem včetně první stránky historie. Očekávaná `matchVersion` je desetinný řetězec a liší se od verze kalendářové akce. První návrh má `supersedesRevisionId: null`. Každá oprava navazuje na poslední konečnou revizi včetně anulování. Oprava, kontumace, anulování a archivovaná změna vyžadují důvod do 500 znaků. Pole `requiresCorrectionReason` se zapne při opravě nebo zápisu v archivované sezóně. U kontumace důvod vyžaduje přímo zvolený typ rozhodnutí.

První úspěšné potvrzení uzamkne formát a případný ročník soutěže. Změna jejich pravidel od uložení návrhu vrátí při potvrzení `409 RESULT_RULES_CHANGED`. Trenér může stávající návrh zkontrolovat a uložit znovu. Rozpracované návrhy z doby před zavedením snímku pravidel také vyžadují opětovné uložení.

`result` obsahuje `decision`, `ending`, `homeScore`, `awayScore`, `shootoutWinnerHome` a pole `parts` s položkami `{phase,homeScore,awayScore}` v časovém pořadí. U úplného běžného výsledku bez částí pošlete skóre a při nájezdech i vítěze. Při rozpisu částí pošlete ukončení podle poslední fáze, výsledek i vítěze určí server. Kontumace přijímá jen rozhodnutí a prázdné části, skóre se převezme z pravidel. Revize vrací odvozený objekt `score`, části, pořadové číslo, stav, vazbu na předchozí revizi a časy.

Čtení přebírá rozsah detailu akce. Návrh, editor, verzi zápasu a důvod historie vidí správce akce. API výsledku nevrací osobní údaje ze snímku účasti. Zápis provede ADMIN nebo trenér všech klubových týmů akce, po konci zveřejněného zápasu. Archivovanou historii může opravit jen ADMIN. Mutace vyžadují session a CSRF. Přístup vrací 401/403 nebo obecnou 404 pro zápas mimo rozsah. Neplatné skóre a důvod vracejí 400. Zastaralá verze vrací 409 `OPTIMISTIC_LOCK_CONFLICT`, nesprávný základ `RESULT_BASE_CONFLICT` a nezaznamenaná nebo neúplná účast `RESULT_ATTENDANCE_INCOMPLETE`.

Jakmile potvrzení uspěje, zápas v nearchivované sezóně má stav `COMPLETED` a platný výsledek je ihned v tabulce a souhrnných statistikách. Potvrzení i anulování zvýší `resultsRevision` soutěžního ročníku jednou. Doplnění výsledku do starší již dokončené akce ani pozdější anulování její stav nemění.

Starší klient může po potvrzení dál volat `POST /events/{id}/complete`. U už dokončeného zápasu v otevřené sezóně dostane oprávněný uživatel `200` s aktuálním detailem bez dalšího zápisu. Dříve potvrzený zápas, který zůstal `PUBLISHED` v otevřené sezóně, lze stejným endpointem dokončit s aktuální verzí akce, pokud se docházka a nastoupení stále shodují s potvrzeným snímkem. Při rozporu API vrátí `409 RESULT_ATTENDANCE_CHANGED`. Potvrzení opravné revize pak uzavře zápas s aktuálním snímkem. Přechod do `COMPLETED` touto původní cestou zvýší `resultsRevision` právě jednou.

## P6 — soutěžní pořadí

| Metoda a cesta | Výstup a přístup |
| --- | --- |
| GET `/competition-seasons/{id}/standings` | Pořadí všech přihlášených týmů, kritéria, vysvětlení rozdělení či přeskočení shod a `resultsRevision`. ADMIN nebo účet s aktuální vazbou k alespoň jednomu týmu ročníku. |
| GET `/competition-seasons/{id}/matches` | Stránkovaný kalendář zápasů ročníku s týmovými názvy a aktivním skóre. Položky i počty používají stejný rozsah jako kalendář. |
| GET `/team-seasons/{id}/competitions` | Stránka ročníků dostupného sezónního týmu pro navigaci na pořadí. |
| POST `/competition-seasons/{id}/standings/tie-decisions` | ADMIN a CSRF. `{resultsRevision,supersedesDecisionId?,reason,teamSeasonIds}` seřadí úplnou shodnou skupinu po prvním oficiálním zápasu. Při opravě odkazuje na současné rozhodnutí. Vrací aktualizovanou tabulku. |
| GET `/competition-seasons/{id}/standings/tie-decisions` | Stránkovaná historie rozhodnutí včetně důvodů pouze pro ADMIN. |

Tabulka započítá pouze dokončené zápasy s aktivním potvrzeným výsledkem. Součty bodů a skóre jsou desetinné řetězce. Nedohrané zápasy, návrhy a nahrazené nebo anulované revize se do tabulky nezapočítají. Úplná shoda sdílí pořadí. Ruční rozhodnutí platí jen pro danou výsledkovou revizi a nemění součty. Zastaralá revize vrací `409 OPTIMISTIC_LOCK_CONFLICT`, jiná skupina nebo zastaralý předchůdce `409 TIE_GROUP_CONFLICT`.

## P6 — individuální a týmové statistiky

| Metoda a cesta | Vstup a účinek |
| --- | --- |
| GET `/statistic-definitions` | ADMIN. Stránkovaný seznam s aktuální verzí každé definice. Volitelný filtr `sportId`. |
| POST `/statistic-definitions` | ADMIN a CSRF. `{sportId,specification}` založí aktivní definici a vrátí ji s první revizí a stavem 201. |
| GET `/statistic-definitions/{id}/versions` | ADMIN. Stránkovaná historie specifikací. |
| POST `/statistic-definitions/{id}/versions` | ADMIN a CSRF. `{version,specification}` přidá novou revizi a vrátí aktuální definici. |
| PATCH `/statistic-definitions/{id}/active` | ADMIN a CSRF. `{version,active}` změní nabídku pro nový zápis a vrátí aktuální definici. |
| GET `/players/{id}/statistics` | Vlastní hráč, schválený rodič, ADMIN nebo aktuální trenér v rozsahu svěřených sezónních týmů. Volitelný filtr `seasonId`. |
| GET `/team-seasons/{id}/statistics` | ADMIN nebo účet s aktuálním čtením daného sezónního týmu. |

`specification` obsahuje `name,valueType,aggregation,unit,minValue,maxValue`. Meze jsou volitelné numerické řetězce. Platné kombinace jsou INTEGER/DECIMAL + SUM/AVG/MIN/MAX/COUNT/NONE, BOOLEAN + COUNT_TRUE/COUNT/NONE a TEXT + COUNT/NONE. Mutace očekávají `version` jako řetězec. Stará verze vrací 409 `OPTIMISTIC_LOCK_CONFLICT`. U použité definice lze novou revizí změnit název. Pokus o změnu typu, jednotky, mezí nebo agregace vrací 409 `CONFIGURATION_LOCKED`. Změna významu vyžaduje novou definici.

V editoru výsledku obsahuje `statisticOptions` aktuální definice sportu a hráče, kteří podle docházky nastoupili. Položka `statistics` v návrhu obsahuje `{playerId,statisticDefinitionId,statisticDefinitionVersionId}` a právě jednu hodnotu `integerValue`, `decimalValue`, `booleanValue` nebo `textValue`. Čísla se přenášejí jako přesné řetězce. V běžném výsledku chybějící pole `statistics` zachová předchozí hodnoty. Prázdné pole je výslovně odstraní. Kontumace žádné hodnoty nepřijímá. Potvrzení znovu ověří docházku a nastoupení. Správce zápasu v historii vidí hodnotu s názvem a jednotkou původní revize.

Souhrn vrací `{played,teamTotals,values,seasons}`. `teamTotals` obsahuje u týmu výhry, remízy, prohry a součet skóre pro a proti. U hráče vrací `seasons` dostupné sezóny a `played` počet skutečných nastoupení. Agregované výsledky vracejí desetinné řetězce `value` a `sampleCount`. Při absenci hodnot je `value` pro SUM a počítací agregace `"0"` a pro AVG/MIN/MAX `null`. `NONE` se zobrazuje jen v zápase. Oficiální souhrny zahrnují aktivní potvrzené revize dokončených zápasů a opravy i anulování se projeví při dalším čtení.

## P7 — příspěvky, platby a výzvy

STANDARD `/fees` používá `GET /me/fees`. Rodičovské `GET /me/children/{playerId}/fees` vyžaduje schválenou vazbu. ADMIN používá `GET /fees`. Všechny tři seznamy vrací `{assessments,totals}` se stránkovanými předpisy a součty všech nezrušených předpisů v odpovídajícím rozsahu, po jednotlivých měnách. `GET /fees/{id}` vrací `{assessment,payments}` a `GET /payments/{id}` jednotlivou platbu. Přístup k detailu má správce, vlastník a schválený zástupce. Reference platby, důvod storna a ID aktérů dostává jen správce. CHILD má zakázané celé finanční API.

ADMIN `POST /fees` přijímá `{personId,seasonId,title,amount,currency,dueOn}` a vrací předpis s 201. `PUT /fees/{id}` přijímá `{assessment,assessmentVersion}`, kde `assessment` má stejná pole jako vytvoření. `POST /fees/{id}/cancel` přijímá `{assessmentVersion}`. Obě operace vrací změněný předpis. Částky mají tvar desetinného řetězce s nejvýše dvanácti číslicemi před tečkou a dvěma za ní. Verze předpisu je řetězec, který klient vrací jako `assessmentVersion` při změně. Stavy jsou `UNPAID`, `PARTIALLY_PAID`, `PAID` a `CANCELLED`. Zrušený předpis má nulový zůstatek.

`POST /fees/{feeAssessmentId}/payments` přijme `{id,amount,paidOn,reference,assessmentVersion}`. Klient vygeneruje UUID `id` jednou pro zamýšlený zápis; je přímo `fee_payments.id`, nikoli klíč nové idempotency tabulky. Osoba i měna vyplývají z předpisu, recordedBy/recordedAt doplní server.

Pod zámkem a až po autorizaci: nové UUID + platný zůstatek/verze → 201; již existující UUID + shodný obchodní payload `(feeAssessmentId, normalizovaná amount, paidOn, reference)` → 200 se stávající platbou, bez druhého zápisu. Jiný payload → 409 PAYMENT_ID_CONFLICT. Opakování se vyhodnotí před odmítnutím staré assessmentVersion, která není součást obchodního payloadu; nepřepíše ani již stornovanou platbu.

Timeout neznamená neprovedenou platbu: UI ověří `GET /payments/{id}` nebo nabídne vědomé opakování se stejným UUID/payloadem, nikdy automatické nové UUID. `POST /payments/{id}/cancel {cancellationReason,assessmentVersion}` zaznamená cancelledAt/cancelledBy/cancellationReason na existující platbě. Storno nemaže historii a nevrací peníze; nejde o bránu. Součet platných úhrad nepřekročí předpis ani v souběhu.

U finančních výzev `/notifications` a `/notifications/{id}` vrací `feeAssessmentId` a prázdné `eventId`. Sportovní oznámení mají opačnou kombinaci. Finanční typy jsou `FEE_DUE_SOON`, `FEE_OVERDUE` a správní `FEE_UNDELIVERABLE`. Seznam, detail, počet nepřečtených a označení jako přečtené používají stejný aktuální rozsah pro doručení i přístup k předpisu.

## P8 — týmové konverzace

`/messages` a `/messages/[conversationId]` používají session a CSRF pro všechny změny. Zakladatelem může být kterýkoli přihlásitelný účet s platným týmovým kontextem. Správce potřebuje vlastní účast i vlastní týmový kontext.

| Operace | Smlouva |
| --- | --- |
| `GET /conversations` | Stránkovaný seznam podle času poslední zprávy viditelné účastníkovi, od nejnovější. Bez viditelné zprávy se použije čas založení konverzace. Shodné časy rozhodne vzestupné ID konverzace. |
| `GET /conversations/teams`, `GET /conversations/teams/{teamSeasonId}/candidates` | Stránkované týmy probíhajících nearchivovaných sezón a kandidáti ověření pro vybraný tým. |
| `POST /conversations` | `{teamSeasonId,title,participantIds}`. Název má 1–160 znaků. Seznam obsahuje alespoň jedno další oprávněné a jedinečné ID. Zakladatele přidá server. Vrací detail s 201. |
| `GET /conversations/{id}` | `{conversation,participants,canManageParticipants}`. Detail obsahuje aktivní účastníky a `conversation.readOnly`. |
| `GET /conversations/{id}/candidates` | Stránkovaná nabídka pro zakladatele v otevřené sezóně. Zahrnuje bývalé účastníky s aktuálním týmovým kontextem. |
| `POST /conversations/{id}/participants` | Zakladatel přijímá `{userId}`. Vrací detail s 201. Stávající aktivní účast vrací 409. Opětovné přidání začne nové období účasti, ze kterého účastník vidí zprávy až od nového připojení. |
| `DELETE /conversations/{id}/participants/{userId}` | Zakladatel odebere účastníka v otevřené sezóně. Účastník může ukončit vlastní účast i v archivu. Vrací 204. |
| `GET /conversations/{id}/messages` | Stránkovaná historie od `joinedAt` v pořadí `sentAt DESC, id DESC`. Počty zahrnují stejný rozsah jako položky. |
| `POST /conversations/{id}/messages` | `{id?,body}` s neprázdným textem do 5000 znaků. Autor a čas pocházejí od serveru. Nová zpráva vrací 201. Stejné UUID, konverzace, autor a text po ořezu mezer vrátí již uloženou viditelnou zprávu s 200. Jiné použití stejného UUID vrátí 409 `MESSAGE_ID_CONFLICT`. Bez UUID ho vytvoří server. |

Cizí konverzace a neoprávněné ID kandidáta vracejí 404. Správa účasti jiným aktivním účastníkem vrací 403. Zápis do skončené či archivované sezóny vrací 409 `CONVERSATION_READ_ONLY`. Historie je od připojení včetně tohoto okamžiku. Oznámení mají vlastní schránku a stav přečtení.

## E6 — společná akceptace

Akceptace každé etapy ověří skutečné DTO/OpenAPI, CSRF, scoped seznamy/počty, 401/403/404/409, chybové/prázdné/loading stavy a mobilní UI. Povinné jsou solo ADMIN/trenér bez rodičů, STANDARD rodič více dětí, CHILD bez úniku financí a oba sporty bez změny kódu. E3 navíc ověří potvrzení/opravu/anulování a historii; E4 souběh i opakování plateb se stejným UUID. Tento dokument sám žádnou kontrolu neoznačuje za provedenou.
