library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// A manual rerun uses the last complete report batch, even after a quiet poll.
def threadsByTag = [:]
def rows = '2'

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        string(
            name: 'SOURCE_JOB',
            defaultValue: 'mbabij-test-mysql-repo',
            description: 'Job that archived csv_output/*_no_ai.csv. Blank is not allowed.'
        )
        string(
            name: 'SOURCE_BUILD',
            defaultValue: '',
            description: 'Blank selects the latest tracked CSV batch. The tag job passes its own build number.'
        )
        choice(
            name: 'MODEL',
            choices: [
                'claude-opus',
                'claude-sonnet',
                'claude-haiku',
                'claude-fable',
                'claude-best',
                'claude-opusplan',
                'claude-opus[1m]',
                'claude-sonnet[1m]',
                'claude-fable[1m]',
                'claude-claude-opus-5-5',
                'claude-claude-opus-5',
                'claude-claude-opus-4-8',
                'claude-claude-opus-4-7',
                'claude-claude-opus-4-6',
                'claude-claude-opus-4-5',
                'claude-claude-opus-4-1',
                'claude-claude-opus-4',
                'claude-claude-sonnet-5-5',
                'claude-claude-sonnet-5',
                'claude-claude-sonnet-4-6',
                'claude-claude-sonnet-4-5',
                'claude-claude-sonnet-4',
                'claude-claude-sonnet-3-7',
                'claude-claude-haiku-5-5',
                'claude-claude-haiku-4-5',
                'claude-claude-haiku-3-5',
                'claude-claude-fable-5-1',
                'claude-claude-fable-5',
                'claude-claude-opus-5-5[1m]',
                'claude-claude-opus-5[1m]',
                'claude-claude-opus-4-8[1m]',
                'claude-claude-opus-4-6[1m]',
                'claude-claude-sonnet-5-5[1m]',
                'claude-claude-sonnet-5[1m]',
                'claude-claude-sonnet-4-6[1m]',
                'claude-claude-fable-5[1m]',
            ],
            description: 'claude-<model id>. claude-opus is the default. A versioned id is claude-claude-opus-5-5. This job only lists Claude because the agent runs the claude CLI. cursor, agy, and codex stay available in check_mysql_repo_ai.py for a local run. Fast mode is forced off.'
        )
        choice(
            name: 'EFFORT',
            choices: ['low', 'medium', 'high', 'xhigh', 'max'],
            description: 'claude --effort. Testing default is low.'
        )
        string(
            name: 'LIMIT',
            defaultValue: '2',
            description: 'Testing only. Analyze at most this many rows per CSV. 0 analyzes every row.'
        )
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
        // The sheet job copies csv_ai from this build. Production mode
        // rejects that copy unless this job names the reader.
        copyArtifactPermission('check-mysql-repo-sheet,mbabij-test-mysql-repo-sheet')
    }
    stages {
        stage('Fetch report') {
            steps {
                script {
                    rows = params.LIMIT?.trim() ?: '2'
                    if (!(rows ==~ /[0-9]+/)) {
                        error("LIMIT must be a non-negative integer, got: ${rows}")
                    }
                    def number = params.SOURCE_BUILD?.trim()
                    // Select reports and their optional thread map from the same build.
                    dir('ai-in') {
                        deleteDir()
                        copyArtifacts projectName: params.SOURCE_JOB.trim(),
                            selector: number ? specific(number) : lastSuccessful(),
                            filter: number ? 'csv_output/*_no_ai.csv,slack-threads.json' :
                                'latest/*_no_ai.csv,latest/slack-threads.json',
                            flatten: true, fingerprintArtifacts: false
                        if (!findFiles(glob: '*_no_ai.csv')) {
                            error('No tracked CSV in the selected build')
                        }
                        if (fileExists('slack-threads.json')) {
                            def saved = readJSON(file: 'slack-threads.json', returnPojo: true)
                            threadsByTag = saved instanceof Map ? saved : [:]
                            sh 'rm -f slack-threads.json'
                        }
                    }
                }
            }
        }
        stage('Clone MySQL') {
            steps {
                // A full clone. The review mount is read-only, so a later
                // git show cannot fetch a blob that --filter=blob:none omitted.
                sh """
                    set -o errexit
                    set -o xtrace
                    git clone https://github.com/mysql/mysql-server mysql-server-repo
                """
            }
        }
        stage('Fetch script') {
            steps {
                script {
                    def sandbox = load 'ps/jenkins/sandbox_fetch.groovy'
                    dir('ai-in') { sandbox.fetch(['check_mysql_repo_ai.py']) }
                }
            }
        }
        stage('Analyze') {
            steps {
                script {
                    def limitFlag = (rows ==~ /0+/) ? '' : "--limit ${rows}"
                    withEnv([
                        "AI_LIMIT_FLAG=${limitFlag}",
                        "CLAUDE_CODE_USE_BEDROCK=1",
                        "AI_MODEL=${params.MODEL}",
                        "AI_EFFORT=${params.EFFORT}",
                    ]) {
                        sh '''#!/bin/bash
                            set -o errexit
                            set -o pipefail
                            set -o xtrace
                            mkdir -p csv_ai ai-image
                            # The review container mounts /tmp noexec.
                            PYTHONPATH=ai-in python3 -B - <<'PY'
from check_mysql_repo_ai import install_git_wrapper
install_git_wrapper("ai-image/mysql-ai-git")
PY
                            cat > ai-image/Dockerfile <<'EOF'
FROM python:3.12-bookworm
RUN apt-get update \\
 && apt-get install -y --no-install-recommends git curl ca-certificates \\
 && rm -rf /var/lib/apt/lists/*
COPY --chmod=755 mysql-ai-git/git /usr/local/libexec/mysql-ai-git/git
RUN curl -fsSL https://claude.ai/install.sh -o /tmp/claude-install.sh \\
 && bash /tmp/claude-install.sh \\
 && install -m 755 /root/.local/bin/claude /usr/local/bin/claude
EOF
                            docker build -t mysql-ai-review ai-image
                            # The workspace stays outside. The model can see the
                            # checkout only at /mysql, and that mount is read-only.
                            # csv_ai is the only writable output. --network host
                            # lets Bedrock use the agent instance role.
                            docker run --rm --read-only \\
                                --network host \\
                                --user "$(id -u):$(id -g)" \\
                                --tmpfs /tmp \\
                                --mount "type=bind,src=$WORKSPACE/mysql-server-repo,dst=/mysql,readonly" \\
                                --mount "type=bind,src=$WORKSPACE/csv_ai,dst=/csv_ai" \\
                                --mount "type=bind,src=$WORKSPACE/ai-in,dst=/in,readonly" \\
                                -e HOME=/tmp \\
                                -e PYTHONDONTWRITEBYTECODE=1 \\
                                -e CLAUDE_CODE_USE_BEDROCK \\
                                -e MYSQL_AI_GIT_DIR=/usr/local/libexec/mysql-ai-git \\
                                -e AI_MODEL \\
                                -e AI_EFFORT \\
                                -e AI_LIMIT_FLAG \\
                                mysql-ai-review \\
                                bash -lc 'python3 /in/check_mysql_repo_ai.py -i /mysql -o /csv_ai /in/*_no_ai.csv --model "$AI_MODEL" --effort "$AI_EFFORT" $AI_LIMIT_FLAG'
                        '''
                    }
                }
            }
        }
        stage('Notify') {
            steps {
                script {
                    def csvs = findFiles(glob: 'csv_ai/*_ai.csv').collect { it.name }.sort()
                    def threads = []
                    def links = []
                    csvs.each { name ->
                        links << "${BUILD_URL}artifact/csv_ai/${name}"
                        def tag = name.substring(0, name.length() - '_ai.csv'.length())
                        def known = threadsByTag[tag]
                        if (known instanceof List) {
                            threads.addAll(known.findAll { it })
                        }
                    }
                    if (!threads) {
                        echo 'WARNING: no Slack thread id for the analyzed tags. AI result was not posted to Slack.'
                        return
                    }
                    def message = """[${JOB_NAME} #${BUILD_NUMBER}]: AI review finished.
Model: ${params.MODEL}
Effort: ${params.EFFORT}
Limit: ${rows}
CSV:
${links.join('\n')}"""
                    def upload = load 'ps/jenkins/slack_upload.groovy'
                    threads.unique().each { threadId ->
                        def response = slackSend(botUser: true, channel: threadId.toString(),
                            color: '#00FF00', message: message, failOnError: false)
                        if (response == null) {
                            echo "WARNING: Slack reply failed for ${threadId}"
                        }
                        csvs.each { name -> upload.upload(threadId.toString(), "csv_ai/${name}") }
                    }
                }
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: 'csv_ai/*.csv', allowEmptyArchive: true
            script {
                if (currentBuild.currentResult == 'SUCCESS') {
                    load('ps/jenkins/mysql_repo_sheet_trigger.groovy').publish('csv_ai/*_ai.csv')
                }
            }
            sh '''
                sudo rm -rf ./* || true
            '''
            deleteDir()
        }
    }
}
