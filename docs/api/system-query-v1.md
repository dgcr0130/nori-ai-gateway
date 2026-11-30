# 시스템 표준 조회 v1

등록 시스템의 backendUrl에 `POST /internal/ai/v1/query`를 1회 보냅니다. 시스템 token 파일은 Bearer 자격으로, 검증한 subject·위임은 `X-Actor-Subject`·`X-Delegation-Id`로 전달합니다. `X-Request-Id`와 body.jobId는 실행 Job ID입니다. 다른 시스템의 자격·주소를 선택할 수 없습니다.

요청은 `{version:"1",systemId,jobId,toolId,subject,delegationId,permissionDigest,deadline,arguments,targets}`입니다. 입력 시간은 요청 timezone으로 해석한 UTC ISO8601로 변환합니다. 응답은 `{version:"1",systemId,jobId,toolId,status,observedAt,data,missingFields,warnings,retentionMeta,errorCode}`이며 identity와 상태별 HTTP·필드를 검증합니다. 자료는 `data.items:[{ref,text,values}]`이고 config outputSchema는 단건 values에 적용합니다. backend가 최종 리소스 권한을 확인합니다.

요청 UTF-8 64KiB, 응답 1MiB 한도, 연결 최대 2초와 도구 deadline을 적용하며 재시도하지 않습니다. 전송 전 만료·취소는 송신하지 않습니다. 상태·JSON·필드·크기 오류를 성공 0건으로 바꾸지 않습니다. 관측 자료는 마스킹 후 공통 결과·블록·감사로 전달하며 업무 응답을 합치거나 해석하지 않습니다.

도구는 시스템 config tools와 apps·traces·repositories가 활성화하는 logs.search·trace.search·git.searchCode로 구성합니다. 한 번 분류한 실행 목록 0~4개를 실행하며 공통 호출 예산 12회·동일 도구 3회, 문서 회차 2회·보완 1회를 유지합니다. 추론 활성 모드에서는 선택한 의도의 documentSearch에 따라 같은 예산으로 문서를 검색합니다. 본인 권한 LIVE_QUERY는 권한 설명 문서를 함께 검색하고 Flow·데모 관측 조회는 선택한 비문서 조회만 사용합니다. 예산 안에 선택한 전체 근거 단위가 충분하지 않으면 작성 호출 없이 answer.kind=NO_EVIDENCE로 반환하며 원천 장애·부분 상태를 보존합니다.

## TC 본인 권한·시나리오 조회

- `tc.auth.myPermissions`의 인자는 빈 객체이고 targets는 비어 있습니다. 서비스·위임 검증을 통과한 subject로 TC의 활성 사용자와 전체 실효 permissionCodes를 새로 읽습니다. AI 위임의 권한 교집합을 전체 TC 권한으로 반환하지 않습니다. tool 설정의 `authenticatedSelf: true`는 인자 없는 BUSINESS READ에만 적용하며 기존 actor·owner·pdg 결속을 유지합니다. 일반 도구의 빈 권한은 계속 거부합니다. 근거 location의 `accessScope=AUTHENTICATED_SELF`, `actorSubject`, `ref=actor:<subject>`는 Gateway가 검증 후 붙입니다.
- 원래 세션은 인입의 `TcAiIdentityResolver`가 검증합니다. 내부 위임에는 세션 쿠키가 없으므로 원래 세션의 조회 시점 유효성을 다시 검증했다고 하지 않습니다. 응답은 `sessionValidityAtObservation` 누락을 가진 PARTIAL이며 조회시점 권한과 세션 확인 한계를 함께 표시합니다. 일반 권한 코드 설명 문서는 사용자의 보유 권한과 별도 근거입니다.
- `tc.model.flows`는 `{eqp}`만 받으며 EQP_READ·MODEL_READ를 요구합니다. TC가 설비의 연결 modelVersionKey를 확정하고 기존 Flow 조회 서비스로 Identity·Trigger·Action·Collect를 읽습니다. 조회 중 연결 변경은 CONFLICT, 상한·본문 잘림은 PARTIAL입니다. 메시지 정의 목록은 실제 실행 흐름을 대신하지 않습니다.
- `tc.demo.scenarios`는 `{eqp}`와 LIVE_MAP_DEMO_RUN_READ를 사용하고 기존 simulator facade의 시나리오 카탈로그·실행 목록만 읽습니다. 실행의 target에 해당 설비가 있어야 연결 근거가 됩니다. 실행 당시 시나리오 버전·단계가 원천에 없으면 PARTIAL/UNKNOWN이며 현재 카탈로그로 채우지 않습니다. 조회는 실행·중단·업로드를 호출하지 않습니다.
- 종류를 확정할 수 없는 시나리오는 기존 clarification의 `fields:["scenarioKind"]`로 확인합니다. widget은 모델 Message Flow·실행한 데모·배포 절차 중 어느 의미인지 묻습니다. 모델 생성·편집·배포 방법과 데모 방법·원리는 설비 대상 없이 기존 문서 검색을 사용하며 쓰기를 실행하지 않습니다.
- 안내 intent의 `documentQuery`는 분류에 보내는 description과 별개인 서버 검색 보강어입니다. 생략하면 기존 description을 사용하며 문서키·권한·revision·예산 경계는 그대로 적용합니다. 검색 구획 보강만으로 기존 실제 분류 입력을 바꾸지 않습니다.
- `documentQuoteOverview: true`는 명시한 문서키에서 선택된 「절차 개요」를 서버가 표시하도록 지정합니다. 원문·인용은 선택된 현재 자료에서 가져오며 모델이 개요를 생략해도 출력 예산 안의 원문을 보존합니다. 같은 안내의 생성문에 인용에 없는 외국어 글자가 섞이면 그 인용 원문을 표시합니다. 일반 의미 완료를 인증하거나 본인 권한을 문서로 판정하지 않습니다.
