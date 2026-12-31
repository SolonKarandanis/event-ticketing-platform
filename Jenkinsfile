// event-ticketing-platform: deploy a branch to the home-lab staging servers (tickets1, tickets2).
//
// Runs only when you click "Build with Parameters" in Jenkins. Clicking is the approval.
// The job itself is defined in home-lab (Job DSL in JCasC); this file lives in the app repo,
// and Jenkins reads it from the branch you deploy, so each branch carries its own pipeline.
// Pull requests are tested by GitHub Actions (.github/workflows/ci.yml).
//
// Stages:
//   0. Servers up:   tickets1 and tickets2 must answer over SSH, so a stopped server fails in seconds
//   1. Test & Build: ticket-service (Spotless, tests, staging jar), analytics-service (lint, Jest, build),
//                    frontend (lint, check, Vitest), then the release is built once
//   2. Deploy:       migrations once (if ticked), then tickets1, then tickets2, with health checks
//                    and automatic rollback on the server that fails

pipeline {
    agent none

    // Keep these identical to the job definition in home-lab (jcasc jobs), which needs them
    // before this file is even read: BRANCH decides which branch's Jenkinsfile is loaded.
    parameters {
        string(name: 'BRANCH', defaultValue: 'master', description: 'Branch to test and deploy to staging')
        booleanParam(name: 'RUN_MIGRATIONS', defaultValue: true,
                     description: 'Run the database migrations (ticket-service Liquibase + analytics-service Drizzle) once, before deploying')
    }

    options {
        timestamps()
        buildDiscarder(logRotator(numToKeepStr: '30'))
        disableConcurrentBuilds()   // two deploys at once would fight over "current" and the migrations
        skipDefaultCheckout()       // checkouts happen explicitly below
    }

    environment {
        REPO_URL      = 'https://github.com/SolonKarandanis/event-ticketing-platform.git'
        SERVERS       = 'tickets1.home.arpa tickets2.home.arpa'
        DEPLOY_USER   = 'deploy'
        APP_ROOT      = '/opt/tickets'
        KEEP_RELEASES = '5'

        // Frontend settings, baked into the JavaScript at build time (not secret: they end up in the browser)
        VITE_TICKET_SERVICE_URL     = 'https://api.tickets.home.arpa/ticket-service'
        VITE_ANALYTICS_SERVICE_URL  = 'https://analytics.tickets.home.arpa'
        VITE_KEYCLOAK_ISSUER        = 'https://auth.home.arpa/realms/event-ticket-platform'
        VITE_KEYCLOAK_CLIENT_ID     = 'event-ticket-platform-app'
        VITE_STRIPE_PUBLISHABLE_KEY = 'pk_test_REPLACE_ME'     // <-- your Stripe TEST publishable key (pk_test_..., never sk_)
    }

    stages {

        // ------------------------------------------------------------------
        // 0. Servers up: fail fast when tickets1/tickets2 are stopped
        // ------------------------------------------------------------------
        stage('Servers up') {
            agent { label 'docker' }
            steps {
                sshagent(credentials: ['ecomshop-deploy']) {
                    sh '''
                        set -eu
                        down=""
                        for server in $SERVERS; do
                          if ssh -o BatchMode=yes -o ConnectTimeout=5 -o StrictHostKeyChecking=accept-new \
                               "$DEPLOY_USER@$server" true 2>/dev/null; then
                            echo "$server is up."
                          else
                            down="$down $server"
                          fi
                        done
                        if [ -n "$down" ]; then
                          echo "Not reachable:$down. Start them in Proxmox, then build again."
                          exit 1
                        fi
                    '''
                }
            }
        }

        // ------------------------------------------------------------------
        // 1. Test & build on docker-agent
        // ------------------------------------------------------------------
        stage('Test & Build') {
            agent { label 'docker' }
            stages {

                stage('Checkout') {
                    steps {
                        checkout scm   // the branch named in BRANCH, as set in the job definition
                        script {
                            env.COMMIT_FULL = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                            def commit = env.COMMIT_FULL.take(7)
                            def stamp  = sh(script: 'date +%Y%m%d-%H%M', returnStdout: true).trim()
                            env.RELEASE = "${stamp}-${env.BUILD_NUMBER}-${commit}"
                            currentBuild.displayName = "#${env.BUILD_NUMBER} ${params.BRANCH} ${commit}"
                        }
                        sh 'rm -rf reports build && mkdir -p reports'
                    }
                }

                stage('Tests') {
                    parallel {

                        stage('ticket-service') {
                            steps {
                                dir('ticket-service') {
                                    // Tests run with the default (dev) environment file: Testcontainers replaces the
                                    // database anyway, and Liquibase must stay ON so it builds the test schema.
                                    sh './gradlew --no-daemon spotlessCheck test'
                                    // The jar that gets deployed is built with the staging values.
                                    sh './gradlew --no-daemon -Penv=staging bootJar'
                                }
                            }
                            post {
                                always { junit allowEmptyResults: true, testResults: 'ticket-service/build/test-results/test/*.xml' }
                            }
                        }

                        stage('analytics-service') {
                            steps {
                                dir('analytics-service') {
                                    sh '''
                                        npm ci
                                        npx eslint "{src,test}/**/*.ts"
                                        npx prettier --check --no-error-on-unmatched-pattern "src/**/*.ts" "test/**/*.ts"
                                        npm i --no-save jest-junit

                                        JEST_JUNIT_OUTPUT_DIR=../reports JEST_JUNIT_OUTPUT_NAME=analytics-unit.xml \
                                          npx jest --ci --reporters=default --reporters=jest-junit
                                        JEST_JUNIT_OUTPUT_DIR=../reports JEST_JUNIT_OUTPUT_NAME=analytics-e2e.xml \
                                          npm run test:e2e -- --ci --passWithNoTests --reporters=default --reporters=jest-junit

                                        npm run build
                                    '''
                                }
                            }
                        }

                        stage('frontend') {
                            steps {
                                dir('frontend') {
                                    sh '''
                                        # remove the previous build's output, so lint and Prettier only see source code
                                        rm -rf .output dist
                                        npm ci
                                        npm run lint
                                        npm run check
                                        npx vitest run --reporter=default --reporter=junit --outputFile.junit=../reports/frontend-junit.xml
                                    '''
                                }
                            }
                        }
                    }
                }

                stage('Build release') {
                    steps {
                        sh '''
                            set -eu
                            OUT="build/$RELEASE"
                            mkdir -p "$OUT/ticket-service" "$OUT/analytics" "$OUT/web"

                            # ticket-service: the boot jar (not the "-plain" one)
                            JAR=$(ls ticket-service/build/libs/*.jar | grep -v -- '-plain' | head -1)
                            cp "$JAR" "$OUT/ticket-service/app.jar"

                            # analytics-service: compiled code + production-only node_modules
                            cp -r analytics-service/dist \
                                  analytics-service/package.json analytics-service/package-lock.json "$OUT/analytics/"
                            (cd "$OUT/analytics" && npm ci --omit=dev)

                            # frontend: build with the VITE_* values from the environment block
                            (cd frontend && npm run build)
                            cp -r frontend/.output "$OUT/web/.output"

                            du -sh "$OUT"/*
                        '''
                        stash name: 'release', includes: 'build/**'
                    }
                }
            }
            post {
                always { junit allowEmptyResults: true, testResults: 'reports/*.xml' }
            }
        }

        // ------------------------------------------------------------------
        // 2. Migrate, then deploy tickets1, then tickets2
        // ------------------------------------------------------------------
        stage('Deploy') {
            agent { label 'docker' }
            steps {
                sh 'rm -rf build'
                unstash 'release'

                // Migrations run ONCE from here, before any server gets the new code.
                // The app nodes have Liquibase turned off, so two nodes never migrate in parallel.
                script {
                    if (params.RUN_MIGRATIONS) {
                        // ticket-service: Liquibase via the Gradle "migrate" task.
                        // Gradle needs the source (and .git, for gitProperties), so check out the exact commit that was tested.
                        checkout([$class: 'GitSCM',
                                  branches: [[name: env.COMMIT_FULL]],
                                  userRemoteConfigs: [[url: env.REPO_URL]]])
                        withCredentials([string(credentialsId: 'tickets-ticketservice-db-password', variable: 'DB_PASSWORD')]) {
                            dir('ticket-service') {
                                sh './gradlew --no-daemon -Penv=staging migrate'
                            }
                        }

                        // analytics-service: Drizzle. Runs from the checked-out source with the full
                        // (dev) dependencies, because drizzle.config.ts imports drizzle-kit itself.
                        withCredentials([string(credentialsId: 'tickets-analytics-db-url', variable: 'ANALYTICS_DATABASE_URL')]) {
                            dir('analytics-service') {
                                sh 'npm ci && npx drizzle-kit migrate'
                            }
                        }
                    }
                }

                sshagent(credentials: ['ecomshop-deploy']) {
                    sh '''
                        set -eu
                        SSH="ssh -o BatchMode=yes -o StrictHostKeyChecking=accept-new"

                        for server in $SERVERS; do
                          echo "=============== $server ==============="
                          target="$DEPLOY_USER@$server"

                          # 1. Copy the release
                          rsync -az --delete -e "$SSH" "build/$RELEASE/" "$target:$APP_ROOT/releases/$RELEASE/"

                          # 2. Switch, restart, health-check, roll back on failure
                          $SSH "$target" RELEASE="$RELEASE" APP_ROOT="$APP_ROOT" KEEP="$KEEP_RELEASES" 'bash -s' <<'REMOTE'
set -eu
cd "$APP_ROOT"
prev="$(readlink current 2>/dev/null || true)"

switch_to() {
  ln -sfn "$1" current.new && mv -T current.new current
  # one sudo call per service: sudoers allows exactly these three commands
  sudo systemctl restart tickets-api
  sudo systemctl restart tickets-analytics
  sudo systemctl restart tickets-web
}

wait_for() {   # name url tries
  for i in $(seq "$3"); do
    code=$(curl -s -o /dev/null -w '%{http_code}' "$2" || true)
    if [ "$code" = "200" ]; then echo "  $1 is up"; return 0; fi
    sleep 2
  done
  echo "  $1 did NOT come up (last HTTP code: $code)"; return 1
}

switch_to "releases/$RELEASE"

ok=yes
wait_for ticket-service    http://localhost:4005/ticket-service/actuator/health 60 || ok=no
wait_for analytics-service http://localhost:3001/health                         30 || ok=no
wait_for frontend          http://localhost:3000/                               30 || ok=no

if [ "$ok" = no ]; then
  echo "!! Health check failed on $(hostname)."
  journalctl -u tickets-api -u tickets-analytics -u tickets-web -n 40 --no-pager || true
  if [ -n "$prev" ]; then
    echo "!! Rolling back to $prev"
    switch_to "$prev"
  fi
  exit 1
fi

# keep the newest $KEEP releases
ls -1dt releases/*/ | tail -n +$((KEEP + 1)) | xargs -r rm -rf
echo "$(hostname) is healthy on $RELEASE"
REMOTE
                        done
                    '''
                }
            }
            post {
                success { echo "Deployed ${env.RELEASE} (branch ${params.BRANCH})." }
                failure { echo 'Deploy failed. A server that failed its health check was rolled back; servers not yet reached keep the previous release.' }
            }
        }
    }
}
