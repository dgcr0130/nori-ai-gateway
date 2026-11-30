# Gateway 병렬 정원과 설정 적용

`config/ai-gateway.yaml`의 `ai.gateway.capacity.maxRunningJobs`가 Workflow 정원 N입니다. `maxQueuedJobs`는 Q이며 generation/embedding endpoint와 물리 resourceGroup의 `maxConcurrentRequests`가 추론 정원 C입니다. N5/C1을 지원하며 N만5/10/100 이상으로 바꾸어도 TC 앱·위젯·replica·Hikari를 변경하지 않습니다. C1에서는 개별 추론만 유한 대기하고 다른 Workflow는 진행합니다. 큰 N의 실제 운영 성능은 별도 실측 대상입니다.

기존 TC SDK1.0.6의 내부 업무 protocol1이 기본입니다. `systemQuery.<system>.maxConcurrentRequestsPerInstance` 기본8은 Gateway 인스턴스의 실제 HTTP 정원입니다. 생략된 `maxQueuedRequestsPerInstance`는 `(N+Q)×12`로 파생합니다. `queueWaitLimit` 기본60초와 호출/Job/위임의 남은 기한 중 먼저 오는 기한을 지킵니다. 명시한 작은 queue override는 유한 거절을 허용합니다. old/new bundle은 같은 인스턴스 정원을 공유합니다.

송신 START 전 취소는 미송신입니다. START 뒤 취소는 결과를 폐기하고 실제 로컬 HTTP client가 끝나야 HTTP 정원을 반환합니다. HTTP504·단절은 TC handler 종료 증거가 아닙니다. 이 원격 UNKNOWN을 성공으로 바꾸지 않으며 끝난 HTTP의 Gateway 정원을 영구 점유시키지도 않습니다. TC1.0.6 자체8개 처리 슬롯과429 backpressure를 유지합니다. LLM inference의 HELD_UNKNOWN/C는 별도 안전 계약입니다. protocol2는 실제 지원을 확인한 소비자에만 명시합니다.

## 명시 적용과 상태

최초 P08 코드/스키마 배포 후 `AI_RUNTIME_CONFIG_ACTION=APPLY`로 기존 main CI를 실행하는 제품 경로를 제공합니다. 이 모드는 일반 test/package/image/scan/migrate/deploy를 제외하고 다음 job만 순서대로 실행합니다. 이 문서 작성 중 원격 CI나 적용은 실행하지 않았습니다.

한 `runtime-config-apply` job이 `resource_group: gateway-runtime-config`를 전체 구간에 보유합니다. 기존 Java21 Maven 이미지에 공식 Helm3.19.0/kubectl1.32.2 Linux amd64 binary를 고정 SHA256으로 검증하여 일회성 디렉터리에 준비하고 종료 시 제거합니다([Helm 설치](https://helm.sh/docs/intro/install/), [kubectl 설치](https://v1-32.docs.kubernetes.io/docs/tasks/tools/install-kubectl-linux/)). 기존 protected Gateway DB·Kubernetes 자격만 사용합니다.

1. CURRENT·pending·old Job/held inference 네트워크 참조와 activeVersion을 내보냅니다.
2. 정본 target과 참조 합집합으로 Gateway NetworkPolicy만 render/apply합니다. Deployment·이미지·TC·DDL은 적용하지 않습니다.
3. 같은 체크아웃의 정본·expectedVersion으로 의도를 게시하고 상태를 저장합니다. 버전 경쟁은 거절합니다. 네트워크 허용은 활성 성공의 증거가 아닙니다.

명령의 `ACCEPTED`/CI job 성공은 의도 게시 성공입니다. 실제 Gateway 소비자가 immutable bundle·모델 probe·필요한 색인을 준비한 뒤 active/desired/색인을 같은 TX에서 활성화합니다. `stage=COMPLETED`도 normalization 완료를 뜻하지 않습니다. `decision=READY`, `runtimeReady=true`, `normalizationPending=false`를 확인합니다. `AI_RUNTIME_CONFIG_ACTION=STATUS`는 read-only 상태 조회만 수행하며 활성/네트워크를 변경하지 않습니다. 준비 오류는 operation의 `preparation_reason`과 old active의 상태를 구분하여 표시하고 같은 의도를 유계 backoff로 재시도합니다. 성공하면 오류 표시를 정리합니다.

각 전환의 ID는 CI project:pipeline입니다. 응답 유실 시 같은 ID로 재조회/재시도하고 이전 내용으로 돌아가는5→10→100→10→5의 각 의도에는 새 ID를 사용합니다. replica의 오래된 부트 파일이나 재시작은 새 의도를 게시하지 않습니다. old RUNNING은 frozen 모델/색인/권한 참조를 유지하며 축소 시 이미 실행 중인 점유를 강제 반납하지 않습니다. normalization 동안 신규 접수/claim을 제한하고 실제 점유가 현재 desired 아래로 수렴하면 재개합니다.

동시 운영 적용은 같은 Gateway의 CURRENT/network/intent 절차를 순차 수행합니다. 한 CI가 다른 적용의 activeVersion을 변경했으면 실패한 의도를 새 CURRENT로 다시 시작합니다. 네트워크 축소는 현재·pending·old 참조의 합집합을 보존해야 하며 artifact 파일을 생성한 것만으로 정책 적용으로 간주하지 않습니다.

## 모델 주소와 자산

현재/target inference endpoint와 S3 주소에서 Gateway egress의 IP·포트를 파생합니다. DNS 주소는 NetworkPolicy가 DNS 이름을 직접 표현하지 못하므로 기존 `netpol.externalPeers.<host>`의 검증된 /32 또는 namespace/podSelector 매핑을 사용합니다. 누락·잘못된 URL/peer는 render를 거절합니다. N-only 변경에는 주소 매핑을 다시 복사하지 않습니다.

최초 이미지에는 기본 tokenizer와 `config/model-profiles`의 작은 chat-template/usage-cases가 포함됩니다. `/app/config` projected mount에 가리지 않도록 기본 파일은 `/app/tokenizer`·`/app/model-profiles`에 둡니다. 다른 tokenizer/template/usage 자산은 최초 Gateway chart의 `modelAssets.volumes`/`mounts`로 준비한 공유 저장소 경로를 읽기 전용 mount할 수 있습니다. 이후 교체는 그 기존 mount에 새 불변 파일을 준비하고 정본 profile의 경로·SHA·revision을 함께 바꿉니다. old Job/보류 추론이 참조하는 파일은 덮어쓰거나 제거하지 않습니다. 새 경로가 기존 Pod에서 보이지 않거나 hash/model/dimension/usage 계약이 맞지 않으면 준비가 실패하고 old active를 유지합니다. N 변경에는 새 asset/mount/이미지 변경이 없습니다.

## 직접 실행과 복구

동일 코드의 Java21/Gradle9.2.1, Helm3.19.0, kubectl1.32 및 기존 Gateway DB/Kubernetes 자격이 있는 허가된 환경에서 CI와 동등한 순서를 사용할 수 있습니다. 자격을 stdout에 출력하지 않습니다. 아래 네트워크 적용은 운영 변경이므로 실제 실행에는 별도 운영 허가가 필요합니다.

```sh
bash ./gradlew :apps:ai-gateway-app:runtimeConfigStatus -PruntimeConfigStatusMode=CURRENT -PruntimeConfigStatusOutput=build/runtime-config/before.yaml -PruntimeConfigNetworkOutput=build/runtime-config/retained-network-values.yaml
helm template ai-gateway operations/deploy/helm/ai-gateway --namespace tc -f operations/deploy/helm/ai-gateway/values.yaml -f operations/deploy/helm/ai-gateway/values-prod.yaml -f build/runtime-config/retained-network-values.yaml --set-file appConfig=config/ai-gateway.yaml --set-string app.imageTag=config-only --show-only templates/networkpolicy.yaml > build/runtime-config/network-policy.yaml
kubectl apply --namespace tc -f build/runtime-config/network-policy.yaml
expected=$(awk '/^activeVersion:/ {print $2}' build/runtime-config/before.yaml)
bash ./gradlew :apps:ai-gateway-app:runtimeConfigApply -PruntimeConfigSource=config/ai-gateway.yaml -PruntimeConfigRequestId=operator-unique-id "-PruntimeConfigExpectedVersion=$expected"
bash ./gradlew :apps:ai-gateway-app:runtimeConfigStatus -PactivationRequestId=operator-unique-id -PruntimeConfigStatusOutput=build/runtime-config/status.yaml
```

새 source는 derivationContractVersion3입니다. 저장 format1/2와 기존 limit의 bytes/의미는 읽기 전용으로 유지합니다. 최초 구형 Gateway Job 전환은 기존 legacy binding/drain 절차를 따르며 deadline을 새로 시작하거나 구형식 실행을 정상 lease로 꾸미지 않습니다. TC protocol2 전환·TC 배포 ACK는 이 절차의 조건이 아닙니다.
