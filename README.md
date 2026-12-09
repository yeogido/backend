# 여기도

지역의 숨은 명소와 행사, 소상공인 공간을 발견하고  
나만의 여행 코스를 공유하며 여행의 추억을 기록하는 **지역 기반 여행 플랫폼**입니다.

---

## ✨ 주요 기능

### 추천 코스
  공식 추천 코스와 사용자가 직접 만든 우리 동네 추천 코스를 조회하고 공유할 수 있습니다.

### 문화 콘텐츠
  지역별 축제, 공연, 전시 등의 정보를 제공하며 한국관광공사 TourAPI와 연동합니다.

### 여행 기록
  여행 지역, 기간, 사진을 기록하고 스티커를 활용해 여행 기록을 꾸밀 수 있습니다.

### 소상공인 홍보
  사업자 인증을 거쳐 지역 가게의 정보와 홍보 콘텐츠를 등록하고 관리할 수 있습니다.

---

## 🛠️ Tech Stack

### Backend

- Java 21
- Spring Boot
- Spring Data JPA
- Spring Security
- QueryDSL
- Flyway
- Gradle

### Database & Cache

- MySQL
- Redis

### Infrastructure

- AWS EC2
- Amazon RDS
- Amazon S3
- Amazon CloudFront
- AWS Lambda
- Nginx
- Docker
- Docker Hub

### CI/CD

- GitHub Actions

### External API

- 한국관광공사 TourAPI
- 국세청 사업자등록정보 진위확인 API
- Daum 검색 + Gemini 요약

---

## 🏗️ Infrastructure

```text
Client
  │
  ├── API ──> Nginx ──> Spring Boot ──> RDS(MySQL)
  │                         │
  │                         └── Redis
  │
  └── Image ────────────────> S3 ──> CloudFront
```

### EC2 · Nginx · Docker

AWS EC2 Ubuntu 환경에서 서버를 운영하며, Nginx가 HTTPS 요청을 받아 Spring Boot로 전달하는 Reverse Proxy 역할을 합니다.

Spring Boot와 Redis는 Docker 컨테이너로 실행하여 개발 환경과 서버 환경의 차이를 줄였습니다.

### Amazon RDS

MySQL은 EC2와 분리하여 Amazon RDS로 운영하고 있으며, Flyway를 이용해 데이터베이스 스키마 변경 이력을 관리합니다.

### Redis

추천 코스 인기 랭킹과 캐싱 등에 사용하며, 현재 서비스 규모를 고려해 EC2 내부 Docker 컨테이너로 운영합니다.

### S3 · CloudFront

이미지는 Presigned URL을 이용해 클라이언트에서 S3로 직접 업로드합니다.

애플리케이션 서버가 이미지 파일을 직접 처리하지 않도록 구성했으며, 저장된 이미지는 CloudFront CDN을 통해 제공합니다.

### Lambda

Presigned URL 발급 후 실제 콘텐츠에 사용되지 않은 `temp/` 이미지를 일정 주기로 정리합니다.

### External API

외부 API의 인증 정보가 클라이언트에 노출되지 않도록 Spring Boot 서버에서 직접 호출하고 필요한 형태로 가공합니다.

- 한국관광공사 TourAPI
- 국세청 사업자등록정보 진위확인 API

---

## 🚀 CI/CD

GitHub Actions를 이용해 빌드, 테스트 및 배포 과정을 자동화했습니다.

### CI

```text
Pull Request
    ↓
Build & Test
    ↓
Code Review
    ↓
Merge
```

`develop` 브랜치를 대상으로 Pull Request가 생성되면 자동으로 빌드와 테스트를 수행합니다.

### CD

```text
main Merge
    ↓
Docker Image Build & Push
    ↓
EC2에서 새 컨테이너 시작
    ↓
헬스 체크
    ↓
Nginx 트래픽 전환
    ↓
공개 API 검증 및 구버전 종료
```

`main`에 변경이 반영되면 GitHub Actions가 EC2에 블루그린 방식으로 배포합니다. 전환 검증에 실패하면 롤백을 시도하며, 중단된 배포는 재실행하면 이어집니다.

운영 환경에는 `HEALTH_CHECK_URL` 시크릿, 프록시의 `deploymentProbe` 쿼리 및 `X-Yeogido-Deployment-Probe` 응답 헤더 전달, [배포 스크립트](deploy/blue-green.sh)의 업스트림 교체 명령에 대한 비대화형 sudo 권한이 필요합니다.

정기 작업은 작업별 MySQL ShedLock으로 동시 실행을 제어합니다. 최초 전환에서는 Nginx 전환을 검증하고 구버전 컨테이너가 모두 종료된 뒤 `.deploy/scheduling-shared`가 생성됩니다. 이후 배포에서는 두 슬롯이 같은 락을 사용하며, 이 상태 파일을 유지합니다. 최초 전환을 마친 환경에서는 ShedLock을 지원하는 릴리스 이미지 다이제스트를 사용합니다.

#### 실패한 대기 배포 교체

레거시 `app`이 아직 공개 API를 처리하는 환경에서 실행 중인 후보를 교체하거나 정리하려면 Nginx 설정을 한 번 추가합니다.

1. [맵 설정](deploy/nginx-legacy-probe-map.conf)을 `/etc/nginx/conf.d/yeogido-legacy-probe-map.conf`로 복사합니다. 이 파일은 `http` 컨텍스트에서 로드되어야 합니다.
2. [헤더 설정](deploy/nginx-legacy-probe.conf)을 `/etc/nginx/snippets/yeogido-legacy-probe.conf`로 복사합니다. 공개 HTTPS `/api/v1/terms` 요청을 프록시하는 기존 `location`에 `include /etc/nginx/snippets/yeogido-legacy-probe.conf;`를 추가합니다. 해당 위치에서 적용되던 `add_header`와 `proxy_hide_header` 설정을 함께 유지합니다.
3. `sudo nginx -t`로 확인한 뒤 `sudo nginx -s reload`를 실행합니다. 중간 프록시가 있으면 `deploymentProbe` 쿼리와 `X-Yeogido-Legacy-Deployment-Probe` 응답 헤더를 전달해야 합니다.

기록된 이미지가 계속 실패하면 EC2에서 아래 명령으로 대기 중인 배포를 새 이미지 다이제스트로 교체할 수 있습니다. `HEALTH_CHECK_URL`에는 운영 배포와 같은 값을 사용합니다.

```bash
cd /home/ubuntu/app
DEPLOY_IMAGE='<이미지 저장소>@sha256:<새 이미지 다이제스트>' \
HEALTH_CHECK_URL='https://<운영 API 호스트>' \
bash deploy/blue-green.sh --replace-pending
```

스크립트는 Nginx가 이전 슬롯을 가리키고 이전 슬롯의 헬스와 공개 API 응답이 정상일 때 기록을 교체합니다. MySQL 락 도입 전에는 후보에 스케줄러 실행 권한이 넘어가지 않았는지도 확인합니다. 첫 블루그린 전환에서 두 컨테이너가 실행 중이면, 새 요청값이 들어간 Nginx 응답 헤더로 레거시 `app`이 공개 요청을 처리 중임을 확인합니다. 헤더 설정이 없는 환경에서는 처음부터 `app`만 실행 중인 경우 기존 확인 경로를 사용할 수 있습니다. 후보가 트래픽을 받을 가능성이 있거나 확인에 실패하면 기존 기록을 유지합니다.

---

## ❤️ Health Check

Spring Boot Actuator와 GitHub Actions를 이용해 서버 상태를 주기적으로 확인합니다.

```text
Health Check
     ↓
실패 시 재시도
     ↓
최종 실패
     ↓
Discord 알림
```

일시적인 네트워크 오류를 장애로 판단하지 않도록 재시도한 뒤, 지속적으로 실패하는 경우 Discord Webhook으로 알림을 전송합니다.

---

## 🔀 Git Convention

Git Flow를 기반으로 브랜치를 관리합니다.

### Branch

| Branch | Description |
| --- | --- |
| `main` | 안정성이 확인된 코드 |
| `develop` | 개발 통합 및 개발 서버 배포 |
| `feat/*` | 기능 개발 |
| `fix/*` | 버그 수정 |
| `hotfix/*` | 긴급 수정 |
| `refactor/*` | 코드 구조 개선 |
| `docs/*` | 문서 작업 |
| `chore/*` | 설정 및 기타 작업 |

### Branch Naming

```text
타입/이슈번호-작업내용
```

예시

```text
feat/11-course-create
fix/14-login-error
docs/35-api-spec
chore/40-deploy-config
```

---

## 💬 Commit Convention

```text
타입: 작업 내용 #이슈번호
```

예시

```text
feat: 추천 코스 생성 기능 추가 #11
fix: 로그인 오류 수정 #14
docs: README 작성 #35
chore: 배포 환경 설정 추가 #40
```

| Type | Description |
| --- | --- |
| `feat` | 새로운 기능 |
| `fix` | 버그 수정 |
| `hotfix` | 긴급 오류 수정 |
| `refactor` | 코드 구조 개선 |
| `docs` | 문서 작업 |
| `test` | 테스트 코드 |
| `chore` | 설정·빌드 등 기타 작업 |

---

## 🔃 Development Flow

```text
Issue
  ↓
Branch
  ↓
Development
  ↓
Commit
  ↓
Pull Request
  ↓
CI
  ↓
Code Review
  ↓
Merge
  ↓
Deploy
```

- 가능한 경우 작업 전 Issue를 생성합니다.
- `main`, `develop` 브랜치에는 직접 Push하지 않습니다.
- 작업 완료 후 `develop`을 대상으로 Pull Request를 생성합니다.
- 모든 PR은 최소 1명 이상의 Approve 후 Merge합니다.
- Merge 완료 후 작업 브랜치는 삭제합니다.
- PR에는 관련 Issue를 `Resolves: #이슈번호` 형식으로 연결합니다.
