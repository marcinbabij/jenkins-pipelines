library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git'
]) _

// Fills one tab of the EOL tracking spreadsheet from a repo-check CSV.
// The tag job sends *_no_ai.csv and this job copies the template tab.
// The AI job sends *_ai.csv and this job writes the AI Analysis column
// into the tab that already exists.
//
// Credential gdrive-jenkins-key is a Jenkins Secret file: the Google
// service account JSON. It is not an agent environment variable.
// Share the spreadsheet with that account's client_email as Editor.
// The key's GCP project must have the Google Sheets API enabled.
// gcloud-key-file is a different account and cannot be used here.

pipeline {
    agent {
        label 'docker'
    }
    parameters {
        string(
            name: 'SPREADSHEET',
            defaultValue: 'https://docs.google.com/spreadsheets/d/1ENYi48flpDNM1JZUzIYVJd_Kb_dW8YfYKvoiA7EKd3Q/',
            description: 'EOL tracking spreadsheet URL or id. The service account must be an Editor on this file.'
        )
        string(
            name: 'TEMPLATE_TAB',
            defaultValue: 'template',
            description: 'Tab copied when the tag has no sheet yet. Row 1 is the header. Row 2 carries the dropdowns and conditional formatting.'
        )
        string(
            name: 'SOURCE_JOB',
            defaultValue: 'mbabij-test-mysql-repo',
            description: 'Job that archived the CSV. The tag job and the AI job pass their own name.'
        )
        string(
            name: 'SOURCE_BUILD',
            defaultValue: '',
            description: 'Blank uses the latest tracked tag batch or the last successful build for a custom filter.'
        )
        string(
            name: 'CSV_FILTER',
            defaultValue: 'csv_output/*_no_ai.csv',
            description: 'Artifact filter. The tag job uses csv_output/*_no_ai.csv. The AI job uses csv_ai/*_ai.csv.'
        )
    }
    options {
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '10', artifactNumToKeepStr: '10'))
        timestamps()
    }
    stages {
        stage('Fetch CSV') {
            steps {
                script {
                    def number = params.SOURCE_BUILD?.trim()
                    def filter = params.CSV_FILTER.trim()
                    if (!number && filter == 'csv_output/*_no_ai.csv') {
                        filter = 'latest/*_no_ai.csv'
                    }
                    dir('reports') {
                        deleteDir()
                        copyArtifacts projectName: params.SOURCE_JOB.trim(),
                            selector: number ? specific(number) : lastSuccessful(),
                            filter: filter, flatten: true, fingerprintArtifacts: false
                        if (!findFiles(glob: '*.csv')) {
                            error("No CSV matched ${filter}")
                        }
                    }
                }
            }
        }
        stage('Fetch script') {
            steps {
                script {
                    load('ps/jenkins/sandbox_fetch.groovy').fetch(['fill_eol_sheet.py'])
                }
            }
        }
        stage('Fill sheet') {
            steps {
                script {
                    def spreadsheet = params.SPREADSHEET?.trim()
                    if (!spreadsheet) {
                        error('SPREADSHEET is empty. Set the tracking spreadsheet URL on this job.')
                    }
                    def template = params.TEMPLATE_TAB?.trim() ?: 'template'
                    withCredentials([file(credentialsId: 'gdrive-jenkins-key', variable: 'GDRIVE_KEY_FILE')]) {
                        withEnv([
                            "SPREADSHEET=${spreadsheet}",
                            "TEMPLATE_TAB=${template}",
                        ]) {
                            sh '''
                                python3 fill_eol_sheet.py \\
                                    --spreadsheet "$SPREADSHEET" \\
                                    --template "$TEMPLATE_TAB" \\
                                    --key-file "$GDRIVE_KEY_FILE" reports/*.csv
                            '''
                        }
                    }
                }
            }
        }
    }
    post {
        always {
            deleteDir()
        }
    }
}
