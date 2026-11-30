library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

def MYSQL_REPO = 'https://github.com/mysql/mysql-server'
def SlackChannels = ['#marcinbabij-notifications']
def SLACK_THREADS = 'slack-threads.json'
def AI_JOB = 'mbabij-test-mysql-repo-ai'
def revisions = [:]
def refresh = [:]
def corrections = [:]
def mapHash = ''
def checkpoint = 'slack-threads.json,latest/*,MySQL.cve-rev,csv_state/*_no_ai.csv,MySQL.last'
def threads = [:]
def newTags = []
def reports = [:]
def seeded = false
def useMap = false
def limitFlag = ''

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

void generateReport(String oldTag, String newTag, String directory, boolean useMap, String limit = '') {
    withEnv(["OLD_TAG=${oldTag}", "NEW_TAG=${newTag}", "OUTPUT=${directory}"]) {
        sh """
            set -e
            python3 check_mysql_repo.py -i mysql-server-repo -o "\$OUTPUT" \\
                ${params.GENERATE_PER_COMPONENT_CSV ? '-g' : ''} \\
                ${useMap ? '--cve-json cpu-bug-cve.json' : ''} \\
                ${limit} "\$OLD_TAG" "\$NEW_TAG"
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

// Compare by patch identity so a reordered report cannot move a CVE to another row.
@NonCPS
Map cveColumns(String text) {
    def lines = text.readLines()
    def header = lines.first().split(';', -1)
    def commit = header.findIndexOf { it.startsWith('Commit in ') }
    def cve = header.findIndexOf { it == 'CVE' }
    def cvss = header.findIndexOf { it == 'CVSS' }
    if (commit < 0 || cve < 0 || cvss < 0) {
        throw new IllegalArgumentException('Missing Commit, CVE or CVSS column')
    }
    def rows = [:]
    lines.drop(1).each { line ->
        def fields = line.split(';', -1)
        def hash = fields[commit].split('"').find { it ==~ /[0-9a-fA-F]{7,40}/ }
        if (!hash || rows.containsKey(hash)) {
            throw new IllegalArgumentException("Invalid or duplicate commit: ${fields[commit]}")
        }
        rows[hash] = [fields[cve], fields[cvss]]
    }
    return rows
}

@NonCPS
List cveColumnChanges(String previous, String current) {
    def before = cveColumns(previous)
    def after = cveColumns(current)
    def changes = []
    (before.keySet() + after.keySet()).each { hash ->
        def old = before[hash] ?: ['', '']
        def updated = after[hash] ?: ['', '']
        if (old != updated) {
            changes << "${hash}: CVE '${old[0]}' -> '${updated[0]}'; CVSS '${old[1]}' -> '${updated[1]}'"
        }
    }
    if (before.size() != after.size()) {
        changes << "row count ${before.size()} -> ${after.size()}"
    }
    return changes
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
            defaultValue: 'mbabij-test-oracle-cpu',
            description: 'Jenkins job that archives cpu-bug-cve.json. Blank leaves the CVE and CVSS columns empty.'
        )
        string(
            name: 'LIMIT',
            defaultValue: '0',
            description: 'Testing only. Positive limits sample each CSV without tag notifications or a checkpoint update. 0 writes the full range.'
        )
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
                    def rows = params.LIMIT?.trim() ?: '0'
                    if (!(rows ==~ /[0-9]+/)) {
                        error("LIMIT must be a non-negative integer, got: ${rows}")
                    }
                    limitFlag = (rows ==~ /0+/) ? '' : "--limit ${rows}"

                    // A quiet scan is NOT_BUILT. Restore one completed checkpoint,
                    // including the last report batch for manual AI runs.
                    sh '''
                        rm -rf MySQL.last MySQL.cve-rev MySQL.newtags slack-threads.json \\
                            latest csv_state csv_output csv_refresh cpu-bug-cve.json
                    '''
                    def run = currentBuild.previousBuild
                    // PS3 builds through #12 archived a text CVE index. Seed fresh JSON.
                    while (run != null && run.number > 12) {
                        if (run.result in ['SUCCESS', 'UNSTABLE', 'NOT_BUILT']) {
                            copyArtifacts projectName: env.JOB_NAME, selector: specific("${run.number}"),
                                filter: checkpoint, optional: true, fingerprintArtifacts: false
                            if (fileExists('MySQL.last')) {
                                break
                            }
                        }
                        run = run.previousBuild
                    }
                    threads = readMap(SLACK_THREADS)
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

                    def mapJob = params.BUG_MAP_JOB == null ? 'mbabij-test-oracle-cpu' : params.BUG_MAP_JOB.trim()
                    revisions = limitFlag ? [:] : readMap('MySQL.cve-rev')
                    if (mapJob && (reports || revisions)) {
                        copyArtifacts projectName: mapJob, selector: lastSuccessful(),
                            filter: 'cpu-bug-cve.json', optional: reports.isEmpty(), fingerprintArtifacts: false
                        useMap = fileExists('cpu-bug-cve.json')
                        if (useMap) {
                            mapHash = sha256(file: 'cpu-bug-cve.json')
                            refresh = revisions.findAll { tag, rev ->
                                rev.hash != mapHash && !reports.containsKey(tag)
                            }
                        }
                    }
                }
            }
        }
        stage('Process New Tags') {
            when { expression { !reports.isEmpty() || !refresh.isEmpty() } }
            steps {
                script {
                    sh "git clone --filter=blob:none ${MYSQL_REPO} mysql-server-repo"
                    load('ps/jenkins/sandbox_fetch.groovy').fetch(['check_mysql_repo.py'])
                    reports.each { tag, previous ->
                        generateReport(previous, tag, 'csv_output', useMap, limitFlag)
                        if (useMap && !limitFlag) {
                            revisions[tag] = [old: previous, hash: mapHash]
                            withEnv(["TAG=${tag}"]) {
                                sh 'mkdir -p csv_state && cp "csv_output/${TAG}_no_ai.csv" csv_state/'
                            }
                        }
                    }
                    refresh.each { tag, rev ->
                        generateReport(rev.old, tag, 'csv_refresh', true)
                        def file = "${tag}_no_ai.csv"
                        def previous = "csv_state/${file}"
                        def changes = fileExists(previous)
                            ? cveColumnChanges(readFile(previous), readFile("csv_refresh/${file}"))
                            : ['previous CSV was not archived']
                        if (!changes) {
                            // Only changed tabs may reach the sheet job.
                            revisions[tag].hash = mapHash
                            withEnv(["REPORT_FILE=${file}"]) {
                                sh 'mv "csv_refresh/$REPORT_FILE" csv_state/'
                            }
                            return
                        }
                        def summary = changes.take(30).join('\n')
                        if (changes.size() > 30) {
                            summary += "\nand ${changes.size() - 30} more"
                        }
                        corrections[tag] = "${tag} (${rev.old} -> ${tag})\n${summary}"
                    }
                }
            }
        }
        stage('Send Notifications') {
            when { expression { !limitFlag } }
            steps {
                script {
                    corrections.each { tag, summary ->
                        def message = "[${env.JOB_NAME}]: CVE map changed after ${tag} was already recorded.\n${summary}"
                        echo message
                        def saved = threads[tag]
                        def targets = saved instanceof List && saved ? saved : SlackChannels
                        targets.each { channel ->
                            slackSend botUser: true, channel: channel.toString(), color: '#FFA500',
                                message: message, failOnError: false
                        }
                    }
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
                            def upload = load 'ps/jenkins/slack_upload.groovy'
                            ids.each { id ->
                                reports.keySet().each { tag -> upload.upload(id, "csv_output/${tag}_no_ai.csv") }
                            }
                        }
                    }
                }
            }
        }
        stage('Persist State') {
            when { expression { !limitFlag } }
            steps {
                script {
                    writeJSON file: SLACK_THREADS, json: threads
                    if (reports) {
                        // Replace the batch as a whole. A 9.x-only or refresh-only
                        // success must carry the previous CSVs and their thread IDs.
                        dir('latest') { deleteDir() }
                        sh 'mkdir -p latest && cp csv_output/*_no_ai.csv slack-threads.json latest/'
                    }
                    writeJSON file: 'MySQL.cve-rev', json: revisions
                    sh 'mv -f MySQL.current MySQL.last'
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
                    } else if (corrections) {
                        text = 'CVE map changed. Refreshed recorded tag CSV.'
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
            archiveArtifacts artifacts: "${checkpoint},mysql-status.txt,MySQL.newtags,csv_output/**/*.csv,csv_refresh/**/*.csv",
                allowEmptyArchive: true
            script {
                if (currentBuild.currentResult == 'SUCCESS' && reports) {
                    try {
                        build job: AI_JOB, wait: false, propagate: false, quietPeriod: 60,
                            parameters: [string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER)]
                    } catch (InterruptedException err) {
                        throw err
                    } catch (Exception err) {
                        echo "WARNING: did not start ${AI_JOB}: ${err}"
                    }
                    load('ps/jenkins/mysql_repo_sheet_trigger.groovy').publish('csv_output/*_no_ai.csv')
                }
                if (currentBuild.currentResult == 'SUCCESS' && corrections) {
                    def sheet = load 'ps/jenkins/mysql_repo_sheet_trigger.groovy'
                    if (sheet.publish('csv_refresh/*_no_ai.csv', true)) {
                        corrections.keySet().each { tag -> revisions[tag].hash = mapHash }
                        // A manual sheet rerun must not undo a published correction.
                        sh '''
                            mkdir -p csv_state
                            cp csv_refresh/*_no_ai.csv csv_state/
                            for csv in csv_refresh/*_no_ai.csv; do
                                if [ -f "latest/${csv##*/}" ]; then cp "$csv" latest/; fi
                            done
                        '''
                        writeJSON file: 'MySQL.cve-rev', json: revisions
                        archiveArtifacts artifacts: 'MySQL.cve-rev,csv_state/*_no_ai.csv,latest/*_no_ai.csv'
                    } else {
                        echo 'WARNING: CVE refresh pending. The next poll retries publication.'
                    }
                }
            }
        }
        cleanup {
            deleteDir()
        }
    }
}
