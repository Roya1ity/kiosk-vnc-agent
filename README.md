# kiosk-vnc-agent

> A fork of [droidVNC-NG](https://github.com/bk138/droidVNC-NG) 2.22.3 (GPL-2.0) for viewing and controlling unattended Android kiosks through an outbound relay connection: no inbound ports, no built-in web viewer, screen sharing only when the relay asks for a session. This is not an official droidVNC-NG release. The original README is kept as [README-upstream.md](README-upstream.md). The documentation below is in Korean.

무인 안드로이드 키오스크를 원격으로 보고 조작하기 위한 앱이다. [droidVNC-NG](https://github.com/bk138/droidVNC-NG) 2.22.3(GPL-2.0)을 고친 판이며, 이 저장소의 소스 전체는 원본과 같은 **GNU GPL 2.0**으로 공개한다(`COPYING`). droidVNC-NG 공식 판이 아니다.

## 원본과 다른 점

| 바꾼 것 | 까닭 |
|---|---|
| 설치 패키지 이름 · 앱 이름 · 서버 주소를 설정 파일(`private/app-config.properties`)에서 받는다 | 원본과 함께 깔려도 섞이지 않게 · 쓰는 곳마다 다른 값을 소스에 두지 않게. 자바 패키지(namespace)는 네이티브 함수 이름 때문에 원본 그대로 둔다 |
| 들어오는 포트(5900 · 5800)를 열지 않는다 · 내장 웹 뷰어를 뺐다 | 가게 와이파이의 다른 기기가 키오스크에 붙지 못하게 |
| `AgentService` — 중계기로 늘 붙어 있는 대기 연결(TLS · 중계기 공개키 지문 고정) | 밖에서 들어갈 수 없는 매장 망에서도 [접속] 한 번으로 붙게 |
| `SessionBridge` — [접속] 때만 화면 보내기를 켜고, 기기 안 임시 구멍(127.0.0.1 · 한 번만 받음)으로 역연결시켜 중계기로 넘긴다 | 하루 종일 화면을 찍지 않게. 화면 바이트는 TLS로만 지나간다 |
| `ProvisionProvider` — adb 셸(uid 2000) · 루트만 부를 수 있는 등록 통로 | 기기 비밀이 USB 선으로만 지나가게 |
| 접근성이 꺼지면 `WRITE_SECURE_SETTINGS`(세팅 때 adb로 부여)로 스스로 다시 켠다 | 무인 기기라 누를 사람이 없다 |
| 권한을 묻는 창을 띄우지 않는다 · 앱이 죽었다 다시 떠도 화면 보내기를 혼자 켜지 않는다 | 무인 기기 · 세션은 중계기 명령으로만 시작 |
| `MainService`를 바깥 앱에 공개하지 않는다 · 알림(broadcast)은 앱 안에서만 · 관리 화면 · 공유 화면 · 관리 설정(App Restrictions)을 뺐다 | 다른 앱이 원격을 켜거나 다른 서버로 보내지 못하게 |
| 상태 화면 · 오픈소스 고지 화면(GPL 전문 · libjpeg-turbo · Bouncy Castle) | GPL · MIT 고지 의무 |
| `Enroll` — 등록 안 된 앱이 숫자 6자리를 띄우고, 직원이 관리 서버(CRM)에서 승인하면 기기 비밀을 받아 간다 | USB 없이 다른 원격 프로그램으로 깔 때(아래 「원격 등록」) |
| `AutoSetup` · `AutoSetupService` · `adb/` — 이 기기 자신의 무선 디버깅에 adb로 붙어 권한을 넣고 무선 디버깅을 끈다 | USB 없이 화면 공유 · 접근성 권한을 넣으려고 |

원본 파일을 고친 곳에는 `FORK:` 주석을 달고, 새 파일은 `app/src/main/java/kioskagent/`에 둔다.

## 원본에서 바꾼 파일

원본 droidVNC-NG 2.22.3(태그 `v2.22.3`)에서 2026년 12월에 바꿨다(GPL-2.0 2조 (a)). 글로 된 파일은 머리에 `Modified 2026-12 for kiosk-vnc-agent` 표시가 있다.

| 구분 | 파일 |
|---|---|
| 고침 | `app/build.gradle` · `app/src/main/AndroidManifest.xml` · `app/src/main/keepRules/rules.keep` · `app/src/main/res/values/strings.xml` · `.gitignore` · `.github/workflows/ci.yml` |
| 고침(자바 · 코틀린, `app/src/main/java/net/christianbeier/droidvnc_ng/` 아래) | `MainService.java` · `autostart/OnBootReceiver.java` · `autostart/OnPackageReplacedReceiver.kt` · `input/InputRequestActivity.java` · `server/NotificationRequestActivity.java` |
| 바꿈(중립 아이콘) | `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` · `ic_launcher_round.xml` · `mipmap-*dpi/ic_launcher.png` · `ic_launcher_round.png` |
| 뺌 | `ui/MainActivity.java` · `ui/ShareActivity.kt` · `ui/WebViewActivity.kt` · `input/InputKeyShortcutSetupActivity.kt` · `mipmap-*dpi/ic_launcher_foreground.png` · 내장 웹 뷰어 연결(`app/src/main/assets/novnc/`) · 원본 홍보 · 스토어 자료(`fastlane/` · `logo.svg` · `notifications.svg` · `playstore-*.xcf`) · 원본 후원 · 이슈 양식(`.github/FUNDING.yml` · `.github/ISSUE_TEMPLATE/`) |
| 이름 바꿈 | 원본 `README.md` → `README-upstream.md` |
| 더함 | `app/src/main/java/kioskagent/` 전부 · `app/src/main/res/values/strings_agent.xml` · `colors_agent.xml` · `app/src/main/res/drawable/agent_launcher_fg.xml` · `app/src/main/assets/licenses/` · `app-config.properties.example` · 이 `README.md` |

`doc/`는 원본 문서 그대로다. 이 판에서는 다른 앱이 원격을 켜는 통로(`doc/Intent-Interface.md`)와 관리 설정(App Restrictions)이 막혀 있다.

## 쓰는 곳마다 다른 것 — `private/`

저장소 루트의 `private/` 폴더는 `.gitignore`에 있어 올라가지 않는다. 여기에 둔다:

| 자리 | 무엇 |
|---|---|
| `private/app-config.properties` | 설치 패키지 이름 · 앱 이름 · 중계기 주소 · 포트 · SNI · WebSocket 경로 · 공개키 지문 · CRM 주소 · 소스 공개 주소 · adb 키 이름. 키와 뜻은 루트의 **`app-config.properties.example`**. 🔴 없으면 빌드가 멈춘다 |
| `private/res/` (없어도 됨) | 저장소의 중립 문구 · 아이콘을 덮을 리소스. 같은 이름 · 같은 폴더(예: `values/` 안 `agent_status_hint` 문구 · `mipmap-*/ic_launcher.png` · `mipmap-anydpi-v26/ic_launcher.xml`)로 두면 디버그 · 릴리스 빌드에서 그쪽이 쓰인다 |

저장소에 든 문구는 「관리 화면」처럼 이름 없는 말로, 아이콘은 이름 없는 모니터 그림으로 되어 있다.

## 빌드

- JDK 21 · Android SDK(compileSdk 37) · NDK · CMake 3.22.1. 하위 모듈(libvncserver · libjpeg-turbo · noVNC)을 함께 받는다(`git clone --recursive`).
- 윈도우에서는 경로에 한글 등 ASCII 밖 글자가 없는 곳에서 빌드하고, CMake의 `ninja`가 PATH에 있어야 한다(`<SDK>\cmake\3.22.1\bin`).

```
mkdir -p private && cp app-config.properties.example private/app-config.properties   # 값 채우기
./gradlew assembleRelease                              # 운영판(prod.*)
./gradlew assembleRelease -PappVariant=local           # 로컬 시험판(local.*)
```

두 판이 있다. 설치 패키지 이름이 달라 한 기기에 같이 깔려도 서로 덮지 않는다. 디버그 빌드(`assembleDebug`)는 판과 상관없이 `debug.*` 값(개발 PC의 시험 중계기 · `adb reverse`)으로 붙는다.

빌드할 때 `-P<키>=값`(예: `-PrelayHost=192.0.2.10`)으로 설정 파일 값을 덮을 수 있다. 지문이 비어 있으면 앱은 연결하지 않는다.

릴리스는 서명 없이 나오므로(`app-release-unsigned.apk`) 빌드 도구의 `apksigner sign --ks <열쇠> --ks-key-alias <별칭> --v4-signing-enabled false …`로 서명한다. 열쇠 · 비밀번호 · 빌드 · 서명 스크립트는 이 저장소에 두지 않는다. 🔴 같은 열쇠로 서명해야 깔린 앱 위에 업데이트가 된다(열쇠를 잃으면 기기마다 지우고 다시 세팅).

## 키오스크 세팅(adb)

`<패키지>` = 설정 파일의 `applicationId`.

```
adb install -r -g app.apk
adb shell pm grant <패키지> android.permission.WRITE_SECURE_SETTINGS
adb shell appops set <패키지> PROJECT_MEDIA allow
adb shell appops set <패키지> SYSTEM_ALERT_WINDOW allow
adb shell dumpsys deviceidle whitelist +<패키지>
adb shell settings put secure enabled_accessibility_services <기존 값>:<패키지>/net.christianbeier.droidvnc_ng.InputService
adb shell settings put secure accessibility_enabled 1
adb shell content call --uri content://<패키지>.provision --method set --arg <기기번호>.<기기비밀>
adb shell content call --uri content://<패키지>.provision --method status
```

## 원격 등록

USB 없이: 직원이 다른 원격 프로그램으로 키오스크에 들어가 브라우저로 관리 서버의 설치 안내 주소를 열고 이 앱을 받는다.

1. **등록** — 기기 비밀이 없으면 상태 화면이 `POST /api/remote-enroll/pair`(`platform: "android"`)로 숫자 6자리와 비밀 표를 받아 띄운다. 직원이 관리 서버에서 그 숫자로 가게 · 자리를 고르면, 앱이 표로 물어 승인을 보고 `POST /api/remote-enroll/pair/android`로 `provision`(기기번호.비밀)을 받는다 — USB 세팅이 `content call`로 넣는 값과 같다(`Enroll` · `CrmApi`). 관리 서버 주소는 빌드 값 `CRM_BASE`(설정 파일 `crmBase` · 비우면 중계기와 같은 자리 · `crmPinned=true`면 중계기 지문으로 확인).
2. **[자동 설정]**(안드로이드 11 이상 · 와이파이) — 개발자 옵션 › 무선 디버깅 › 「페어링 코드로 기기 페어링」 창의 숫자 6자리로 이 기기 adbd와 페어링하고(`adb/AdbPairing` · SPAKE2), 연결 자리에 붙어(`adb/AdbShell` · STLS → TLS) USB 세팅과 같은 권한을 넣은 뒤 `adb_wifi_enabled 0`.
   - 숫자는 두 길로 온다: 알림 칸 [숫자 넣기](현장) · **관리 서버에 넣은 숫자**(등록된 기기면 3초마다 `POST /api/remote-devices/android/setup`을 기기 비밀로 부르며 단계도 알림 — `CrmApi.setupPoll`). 안드로이드 12 이상은 알림 칸을 끝까지 내리면 설정 앱이 페어링 창을 닫아서, 원격으로는 관리 서버 길이 확실하다.
   - 페어링 TLS의 키 값(exporter)은 안드로이드 12(API 31)부터 `SSLSockets.exportKeyingMaterial`로, **11은 Bouncy Castle TLS**(`org.bouncycastle:bctls-jdk18on:1.87` · MIT · `adb/BcTls` — 키 값은 `notifyHandshakeComplete`에서만 뽑힌다)로.
   - 연결 자리는 mDNS `_adb-tls-connect._tcp`로 찾고, 6초 안에 못 찾으면 루프백 임시 포트 범위를 훑어 STLS로 답하는 자리를 고른다(`adb/AdbPortScan` · mdnsd가 다시 뜨면 알림이 사라지는 기기가 있다).
3. 안 되면 [간단 설정] — 접근성만(화면은 접근성으로 찍음).

시험용 스위치(디버그판만 · `adb shell setprop`): `debug.agent.force_pair 1`(adb 인증이 꺼진 에뮬레이터에서 바로 붙기를 건너뜀) · `debug.agent.pair_bc 1`(12 이상에서도 Bouncy Castle) · `debug.agent.force_scan 1`(mDNS 연결 자리 무시).
