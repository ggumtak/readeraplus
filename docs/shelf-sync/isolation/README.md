# 동기화 대기와 렌더링 분리 실험

## 실험 설계

[원래 비교](../cross/README.md)에서 사용한 여섯 순열 RPN, NPR, PNR, RNP, NRP, PRN을 두 묶음에 각각 적용했습니다. 두 묶음의 R, P, N은 아래 표처럼 다릅니다. 홀수 회차는 평시, 짝수 회차는 수신 중 넘김을 먼저 실행합니다. 같은 회차의 실행끼리 비교합니다.

| 묶음 | R | P | N |
|---|---|---|---|
| [변경 분리](controls.md) | e893bd4 | e893bd4에서 PdfPages와 PdfActivity만 906485c로 복원 | e893bd4에서 LibraryViews만 906485c로 복원 |
| [채택 결과](final.md) | 221 소스 a38bb05 | e893bd4 | 이번 후보 |

- 각 실행은 새 JVM과 앱 데이터에서 진행합니다. 동일 Linux x86_64 호스트, CPU 할당 4코어, JVM 힙 상한 3GiB, JDK 17, SDK 35, Robolectric API 29 네이티브 그래픽 320×600dp 디버그 구성입니다. 파일 캐시를 지우지 않았습니다. 221 서명 APK를 실기기에서 구동한 시간과 다릅니다.
- [입력 SHA](../cross/manifest.txt)는 서재 1,024권과 3만 문단 EPUB, 128쪽 PDF, 약 96MiB 수신용 EPUB입니다. 각 묶음의 시작과 끝에 대조합니다. 각 파일을 수신한 뒤 별도 SHA 검사를 하고 수신본을 제거합니다. 클라우드 저장소는 루프백 HTTP로 대체했습니다.
- 시간 단위는 ms입니다. 앱 초기화와 서재 Activity 진입, 첫 스크롤과 이후 127회, 각 리더의 첫 그리기와 첫 넘김을 나눴습니다. 각 형식에서 준비 2쪽 후 평시와 다른 책 수신 중 각각 32쪽을 측정합니다. 수신 중 모든 입력은 부분 파일에 데이터가 있고 요청이 완료되기 전에 시작합니다. 페이지 이동부터 Canvas 그리기까지 재며 PDF 애니메이션은 즉시 종료합니다. p95는 한 회차 32개 중 31번째 값입니다. 표는 회차별 값의 중앙값입니다. 정렬과 대조는 첫 호출과 나머지 2회의 중앙값을 구별합니다. 221에는 내 순서와 로컬 대조가 없습니다.
- 힙은 각 페이지 그리기 후 JVM totalMemory − freeMemory 최댓값입니다. GC, 프레임워크, 두 리더가 같은 프로세스에서 실행된 영향이 포함됩니다. 네이티브 픽셀은 Bitmap.allocationByteCount로 구한 표지 LRU와 PDF 페이지 캐시 각각의 최대 보유량입니다. decode는 테스트용 PDF 브리지가 한 번에 복호화하는 한 장의 할당량입니다. 세 값은 각각의 관찰 범위에만 해당하며 전체 네이티브 힙이나 실제 Android PSS를 의미하지 않습니다. 비트맵 참조를 중복 합산하지 않았습니다. 합성 EPUB에는 본문 이미지가 없습니다.
- pdftoppm은 JVM 시작 전 한 번 실행하고 종료하며 별도 자식 프로세스의 ru_maxrss(KiB)를 수집합니다. 페이지 넘김 중에는 실행하지 않습니다. 테스트용 PDF 브리지는 미리 생성한 PNG를 디코딩합니다. 기기 PDF 렌더러의 실제 메모리는 확인하지 못했습니다.
- TSV의 열은 순서대로 회차, 순열, 버전 기호, 수신 우선 여부, 지표, 값입니다. 원자료의 Bytes는 바이트이며 표에서는 MiB로 환산합니다. 일부 지표가 빨라져도 6회 중앙값으로 인과관계나 실기기 회귀 해소를 단정하지 않습니다.

## 변경 선택과 작업 대기

- [분리 실험 원자료](controls.tsv)에서 PDF만 원복하면 열기 중앙값은 148.896 → 134.689ms로 낮아졌고 여섯 회차 중 다섯 번 더 빨랐습니다. 평시 PDF 넘김 p95는 3.611 → 4.045ms로 늘었습니다. 비트맵 캐시 크기는 동일했습니다. 첫 열기의 이점이 확인되지 않은 새 렌더러를 제거하고 221의 PDF 경로를 유지했습니다.
- 같은 실험에서 행 변경만 원복하면 첫 스크롤은 21.510 → 22.094ms, 이후 p50은 6.151 → 6.863ms, p95는 18.374 → 16.340ms였습니다. 연속 스크롤 p50은 6회 중 5회 원복 쪽이 느렸습니다. 같은 문구의 재지정을 생략하는 처리를 유지했습니다. PDF 열기 전의 첫 스크롤도 PDF 원복군에서 달라졌습니다. JVM 준비 상태와 표지 작업 등 변동이 있어 PDF 변경이 스크롤에 영향을 줬다고 판단할 수 없습니다.
- e893bd4의 LibraryActivity 수동 조회, PositionDialog 위치 확인, ProgressSyncPage 전송은 Dispatchers.IO에서 ShelfIO.run을 호출했습니다. 메인 스레드에서 직접 join한 경로는 찾지 못했습니다. 각 캐시 미스와 다운로드가 CompletableFuture.join을 통해 IO 스레드를 점유했습니다. 새 구현은 작업 단위로 한 번 suspendCancellableCoroutine을 사용하고 그 안에서 파일을 순차 처리합니다. 취소 시 대기열에서 작업을 제거하고 진행 중에는 블록마다 취소, 계정 및 동의 상태를 검사합니다. 큐가 차면 호출 스레드에서 실행하지 않고 오류를 전달합니다. 자동 정렬, 리더 진입 시 직접 확인하는 SHA와 기존 위치 저장은 전송 대기열을 거치지 않습니다.
- [QueueProbe](../../../tools/ci/shelf/QueueProbe.kt)는 IO 병렬도를 1로 제한한 테스트에서 동일한 읽기 작업을 래치로 보류하고 두 번째 작업의 500ms 내 실행 여부와 호출 스레드의 스택을 확인합니다. 운영 환경 전체 스레드 풀의 고갈을 시뮬레이션하지 않습니다. UI 테스트는 디스크 작업을 잡아 둔 상태에서 취소 후 같은 책을 다시 받습니다.

## 재현

저장소 루트에서 실행합니다. JDK 17, Android SDK 35, Python 3, ReportLab과 Poppler가 필요합니다. 측정 중 다른 빌드를 실행하지 마세요.

```bash
export CROSS_ROOT="$(mktemp -d)"
CONTROLS=1 bash tools/ci/shelf/cross.sh
bash tools/ci/shelf/rounds.sh "$CROSS_ROOT" RPN NPR PNR RNP NRP PRN
python3 tools/ci/shelf/isolate.py "$CROSS_ROOT/raw.tsv"

export CROSS_ROOT="$(mktemp -d)"
CANDIDATE=5bba4ef4e2b6f6c5416c5b4d39a70b0cdc9cb033 bash tools/ci/shelf/cross.sh
bash tools/ci/shelf/rounds.sh "$CROSS_ROOT" RPN NPR PNR RNP NRP PRN
python3 tools/ci/shelf/isolate.py "$CROSS_ROOT/raw.tsv"
```

## APK와 업데이트 메뉴

[실제 전체 APK 검사값](221-231.txt) · [221 메뉴 표시 문구](offer-231.txt) · [테스트 소스](../../../tools/ci/shelf/UpdateMenuTest.kt)

- GitHub [latest 태그](https://github.com/ggumtak/readeraplus/releases/tag/latest)의 실제 ReaderaPlus-221.apk와 [e893bd4 CI](https://github.com/ggumtak/readeraplus/actions/runs/48922313906) 산출물 16594512532의 ReaderaPlus-231.apk를 확인했습니다. GitHub의 221 자산 다이제스트와 CI ZIP 다이제스트 `58284dfefa3f48fc10be807a5d63de173b7a9d79bc8334e9b60b7ab472831f89`까지 대조했습니다. APK는 저장소에 포함하지 않습니다.
- Build Tools 35.0.0의 apksigner verify와 aapt dump badging으로 확인한 두 패키지는 `com.ggumtak.readeraplus`, 단일 인증서 SHA-256은 `ea9aed1a60878b4ed5635c873d94268540106d332eb4cd814f5d127c06ab9e1c`, versionCode는 221과 231입니다. 221을 두 번 넣은 검증은 버전 상승 조건에서 거부됐습니다.
- 별도 JVM의 221 소스에서 합성 책을 추가하고 읽던 위치와 즐겨찾기를 기록한 뒤 SettingsActivity에서 ‘업데이트 확인’을 눌렀습니다. 네트워크 응답만 검증한 실제 APK의 크기, 파일명과 SHA를 담은 로컬 latest 프리릴리스 JSON으로 바꿨습니다. 기존 파서와 알림창을 거쳐 ‘새 버전이 있습니다 (빌드 231 · 현재 221)’와 전체 24.87MB를 확인했습니다. draft 거부와 동일 버전 제외도 검사합니다.
- ‘나중에’를 누른 뒤 SQLite WAL을 체크포인트하고 DB를 복사했습니다. 후보 소스의 새 JVM에서 이 DB를 열고 같은 ID, 경로, 본문, 즐겨찾기와 오프셋 77을 확인했습니다. 사전 설치된 에뮬레이터, USB 기기 또는 KVM이 없어 APK 덮어쓰기 설치, 설치 승인, 실제 공개 배포 이후의 다운로드, 인증과 Android 메모리 실측은 검증하지 않았습니다. 실제 피드, 계정, 서명 설정, CI는 변경하지 않았습니다.
- 문서가 포함된 최종 커밋의 CI 산출물은 해당 빌드가 끝난 뒤 [PR #9](https://github.com/ggumtak/readeraplus/pull/9)에서 별도로 확인합니다. 커밋을 다시 변경하면 비교할 빌드 자체가 바뀝니다.

```bash
CANDIDATE=e893bd4 bash tools/ci/shelf/upgrade.sh /path/ReaderaPlus-221.apk /path/ReaderaPlus-231.apk
# 다른 후보는 해당 APK와 소스 커밋으로 바꿔 실행합니다.
```

## 채택 결과

[전체 측정값](final.tsv) · [작업자 대기 추적](probe.txt)

- 전용 작업자가 대기 중일 때 e893bd4는 ShelfIO.kt 34행의 CompletableFuture.join에서 호출자를 붙잡았고 같은 IO 실행 슬롯의 다음 작업은 500ms 안에 실행되지 않았습니다. 후보에서는 보류를 풀기 전에 다음 작업이 실행됐습니다.
- Poppler의 별도 메모리 최고치는 분리 실험 9,508KiB, 채택 실험 9,424KiB였습니다. JVM 페이지 넘김 구간에서 실행한 외부 PDF 프로세스는 0개입니다.
- **성능 판정 보류.** 221 → e893bd4 → 후보의 첫 스크롤은 18.145 → 21.015 → 19.438ms, 연속 스크롤 p95는 19.736 → 18.992 → 15.651ms였습니다. PDF 열기는 164.120 → 147.407 → 152.722ms로 분리 실험과 상대 순위가 달랐습니다. 단일 핸들 변경을 유지할 만큼 일관된 열기 이점은 확인되지 않았습니다. 수신 중 PDF 넘김 p95는 5.600 → 6.727 → 9.237ms로 증가했습니다. 첫 수동 정렬, EPUB 열기, 수신 중 EPUB 넘김 p95도 개선되지 않았습니다.
- 새 후보의 수신 중 페이지 직후 JVM 힙 최대 표본은 EPUB 216.281MiB, PDF 245.752MiB였습니다. 221의 282.682MiB와 311.811MiB보다 낮지만 회차별 최대값의 중앙값은 두 형식 모두 221보다 높습니다. 새 후보에서 같은 회차의 수신 중과 평시 힙 차이 중앙값은 EPUB +0.235MiB, PDF −0.414MiB였습니다. 두 조건에서 PDF 페이지 캐시 2.212MiB와 디코딩 비트맵 한 장 1.914MiB는 동일했습니다. 과거 프로세스 RSS 변화의 원인이 다운로드 버퍼나 비트맵이라는 근거는 찾지 못했습니다.
