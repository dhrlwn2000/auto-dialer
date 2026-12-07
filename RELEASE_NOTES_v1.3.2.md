## v1.3.2 — 백그라운드에서 멈춰도 스스로 다시 살아납니다

삼성 One UI 등 배터리 절전이 문자 대기열 서비스를 강제 종료하면, 앱을 다시 열기 전까지
대기 중인 문자가 나가지 않던 문제를 고쳤습니다. 이제 두 겹의 워치독이 서비스를 자동으로 되살립니다.

### 새 기능: 자동 부활(Watchdog)
- **4분 알람 워치독** — `AlarmManager`의 `setAndAllowWhileIdle`(정확 알람 권한이 있으면 `setExactAndAllowWhileIdle`)로
  4분마다 `ServiceWatchdogReceiver`가 깨어나, 문자 대기열 서비스가 없으면 포그라운드 서비스로 다시 시작하고 다음 알람을 재예약합니다. Doze(절전) 상태에서도 동작합니다.
- **15분 백업 워치독** — `WorkManager` 주기 작업(`SmsQueueWatchdogWorker`)이 15분마다 서비스를 확인해,
  알람이 누락돼도 최대 15분 안에 다시 띄웁니다.
- 워치독은 `MainActivity`(앱을 열 때), `BootReceiver`(재부팅·앱 업데이트), `SmsQueueService.onStartCommand`(서비스 시작)에서 항상 등록됩니다.
- 문자 발송 모드나 시트 대기열 사용을 끄면 워치독도 함께 해제되어 배터리를 낭비하지 않습니다.

### 기존 기능은 그대로
- 30초 주기 대기열 확인(1회 최대 5건), WakeLock, 부팅 후 재시작, 배터리 잔량·충전 여부 전송, `sms_result` 보고 모두 유지.

### 설치
- **APK**: [auto-dialer-debug.apk](https://github.com/dhrlwn2000/auto-dialer/releases/download/v1.3.2/auto-dialer-debug.apk)
- `versionCode 6`, `versionName 1.3.2`, minSdk 29 / targetSdk 34
- v1.3.0·v1.3.1과 **같은 서명 키**입니다. 기존 앱을 삭제하지 않고 그대로 덮어 설치하면 됩니다.

### 삼성 폰에서 한 번 더 해 두면 좋은 것
설정 → 애플리케이션 → Auto Dialer → 배터리 → **제한 없음(Unrestricted)** 으로 바꿔 두면
워치독이 더 잘 살아납니다. (앱을 "절전 앱"으로 넣거나 강제 종료하면 알람도 멈추므로 피해 주세요.)
