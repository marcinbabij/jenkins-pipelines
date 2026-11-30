library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

def MYSQL_REPO = 'https://github.com/mysql/mysql-server'
def SlackChannels = ['#mysql', '#eol-dev']
def SLACK_THREADS = 'slack-threads.json'
def S3_PATH = 's3://percona-jenkins-artifactory/percona-server/mysql-monitor'
def checkpoint = 'slack-threads.json,latest/*'
def threads = [:]
def newTags = []
def reports = [:]
def seeded = false
def useMap = false

Map readMap(String path) {
    if (!fileExists(path)) {
        return [:]
    }
    def data = readJSON(file: path, returnPojo: true)
    if (!(data instanceof Map)) {
        error("Invalid checkpoint: ${path}")
    }
    return data
}

void generateReport(String oldTag, String newTag, String directory, boolean useMap) {
    withEnv(["OLD_TAG=${oldTag}", "NEW_TAG=${newTag}", "OUTPUT=${directory}"]) {
        sh """
            set -e
            python3 check_mysql_repo.py -i mysql-server-repo -o "\$OUTPUT" \\
                ${params.GENERATE_PER_COMPONENT_CSV ? '-g' : ''} \\
                ${useMap ? '--cve-json cpu-bug-cve.json' : ''} \\
                "\$OLD_TAG" "\$NEW_TAG"
            csv="\$OUTPUT/\${NEW_TAG}_no_ai.csv"
            test -s "\$csv" || { echo "ERROR: Missing or empty \$csv"; exit 1; }
            count=\$(wc -l < "\$csv")
            if [ "\$count" -le 1 ]; then
                echo "WARNING: CSV file has no commits (only header): \$csv"
            else
                echo "SUCCESS: Generated \$csv with \$((count - 1)) commits"
            fi
        """
    }
}

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        booleanParam(
            name: 'GENERATE_PER_COMPONENT_CSV',
            defaultValue: false,
            description: 'Generate per-component CSV breakdown in addition to the main report'
        )
        booleanParam(
            name: 'FORCE_LATEST_84',
            defaultValue: false,
            description: 'Treat the newest mysql-8.4 tag as new and generate its CSV even when the saved baseline already contains it.'
        )
        string(
            name: 'BUG_MAP_JOB',
            defaultValue: 'check-oracle-cpu',
            description: 'Jenkins job that archives cpu-bug-cve.json. Blank leaves the CVE and CVSS columns empty.'
        )
    }
    triggers {
        // Hourly every month from 2nd week to 4th week (days 8-28)
        cron('H * 8-28 * *')
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
        // Other jobs copy *_no_ai.csv.
        copyArtifactPermission('*')
    }
    stages {
        stage('Check MySQL Repos') {
            steps {
                script {
                    // A quiet scan is NOT_BUILT. Restore one completed checkpoint,
                    // including the last report batch for manual AI runs.
                    sh '''
                        rm -rf MySQL.last MySQL.cve-rev MySQL.newtags slack-threads.json \\
                            latest csv_state csv_output csv_refresh cpu-bug-cve.json
                    '''
                    def run = currentBuild.previousBuild
                    while (run != null) {
                        if (run.result in ['SUCCESS', 'UNSTABLE', 'NOT_BUILT']) {
                            copyArtifacts projectName: env.JOB_NAME, selector: specific("${run.number}"),
                                filter: checkpoint, optional: true, fingerprintArtifacts: false
                            if (fileExists('slack-threads.json')) {
                                break
                            }
                        }
                        run = run.previousBuild
                    }
                    threads = readMap(SLACK_THREADS)
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding',
                            accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: 'AWS_STASH',
                            secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                        sh "aws s3 cp --quiet ${S3_PATH}/MySQL.last MySQL.last || echo 'No S3 baseline'"
                    }
                    seeded = !fileExists('MySQL.last')
                    sh """#!/bin/bash
                        set -eo pipefail
                        export LC_ALL=C
                        git ls-remote --tags --refs ${MYSQL_REPO} | awk -F/ '{print \$3}' | sort > MySQL.current
                        test -s MySQL.current || { echo 'ERROR: git ls-remote returned no tags'; exit 1; }
                        : > MySQL.newtags
                        if [ -f MySQL.last ]; then
                            comm -13 MySQL.last MySQL.current | awk '{print "${MYSQL_REPO}/tree/"\$1}' > MySQL.newtags
                        fi
                    """
                    newTags = readFile('MySQL.newtags').readLines()
                    // Use the same snapshot for the comparison and forced reports.
                    // Only genuinely new tags go to Slack.
                    for (String series : ['mysql-8.0', 'mysql-8.4']) {
                        def force = params.FORCE_LATEST_84 && series == 'mysql-8.4'
                        if (!force && !newTags.any { it.contains("/${series}.") }) {
                            continue
                        }
                        def pair = sh(returnStdout: true, script: """#!/bin/bash
                            set -eo pipefail
                            awk -v prefix='${series}.' 'index(\$0, prefix) == 1' MySQL.current | sort -V | tail -2
                        """).trim().readLines()
                        if (pair.size() != 2 || pair[0] == pair[1]) {
                            error("Need two distinct tags for ${series}")
                        }
                        reports[pair[1]] = pair[0]
                    }

                    def mapJob = params.BUG_MAP_JOB == null ? 'check-oracle-cpu' : params.BUG_MAP_JOB.trim()
                    if (mapJob && reports) {
                        copyArtifacts projectName: mapJob, selector: lastSuccessful(),
                            filter: 'cpu-bug-cve.json', optional: reports.isEmpty(), fingerprintArtifacts: false
                        useMap = fileExists('cpu-bug-cve.json')
                    }
                }
            }
        }
        stage('Process New Tags') {
            when { expression { !reports.isEmpty() } }
            steps {
                script {
                    sh "git clone --filter=blob:none ${MYSQL_REPO} mysql-server-repo"
                    load('ps/jenkins/sandbox_fetch.groovy').fetch(['check_mysql_repo.py'])
                    reports.each { tag, previous ->
                        generateReport(previous, tag, 'csv_output', useMap)
                    }
                }
            }
        }
        stage('Send Notifications') {
            steps {
                script {
                    if (newTags) {
                        def message = """[${JOB_NAME}]: New MySQL tag(s) detected!
Tags: ${newTags.join('\n')}

CSV Reports: ${BUILD_URL}artifact/"""
                        def ids = []
                        SlackChannels.each { channel ->
                            def response = slackSend(botUser: true, channel: channel, color: '#00FF00',
                                message: message, failOnError: false)
                            def id = response?.threadId
                            if (!id && response?.channelId && response?.ts) {
                                id = "${response.channelId}:${response.ts}"
                            }
                            if (id) {
                                ids << id.toString()
                            } else {
                                echo "WARNING: Slack post to ${channel} returned no thread id"
                            }
                        }
                        if (ids) {
                            newTags.each { url -> threads[url.tokenize('/').last()] = ids }
                        }
                    }
                }
            }
        }
        stage('Persist State') {
            steps {
                script {
                    writeJSON file: SLACK_THREADS, json: threads
                    if (reports) {
                        // Replace the batch as a whole. A 9.x-only or refresh-only
                        // success must carry the previous CSVs and their thread IDs.
                        dir('latest') { deleteDir() }
                        sh 'mkdir -p latest && cp csv_output/*_no_ai.csv slack-threads.json latest/'
                    }
                    sh 'mv -f MySQL.current MySQL.last'
                    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding',
                            accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: 'AWS_STASH',
                            secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
                        sh "aws s3 cp --quiet MySQL.last ${S3_PATH}/MySQL.last"
                    }
                }
            }
        }
        stage('Report status') {
            steps {
                script {
                    def text
                    if (reports) {
                        def names = reports.keySet().sort().collect { "${it}_no_ai.csv" }
                        text = "CSV written: ${names.join(',')}"
                    } else if (newTags) {
                        text = "New tags: ${newTags.size()}. No CSV."
                    } else {
                        text = seeded ? 'Seeded tag baseline. No CSV.' : 'No new tags.'
                        if (currentBuild.currentResult == 'SUCCESS') {
                            currentBuild.result = 'NOT_BUILT'
                        }
                    }
                    currentBuild.description = text
                    writeFile file: 'mysql-status.txt', text: text + '\n'
                    echo text
                }
            }
        }
    }
    post {
        always {
            archiveArtifacts artifacts: "${checkpoint},mysql-status.txt,MySQL.newtags,csv_output/**/*.csv",
                allowEmptyArchive: true
        }
        cleanup {
            deleteDir()
        }
    }
}
