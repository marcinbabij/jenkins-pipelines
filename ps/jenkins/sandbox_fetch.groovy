// Paths are fixed by the calling Jenkinsfiles. Keep the token out of tracing.
def fetch(List paths) {
    withCredentials([string(credentialsId: 'Github_Integration', variable: 'GITHUB_API_TOKEN')]) {
        withEnv(["SANDBOX_FILES=${paths.join(' ')}"]) {
            sh '''
                set +x
                set -euf
                base=https://raw.githubusercontent.com/Percona-Lab/mysql-sandbox/mbabij/jenkins
                for path in $SANDBOX_FILES; do
                    echo "$path"
                    rm -f "$path"
                    mkdir -p "$(dirname "$path")"
                    curl -fsSL --retry 3 --retry-all-errors --max-time 60 \\
                        -H "Authorization: token ${GITHUB_API_TOKEN}" -o "$path" "$base/$path"
                done
            '''
        }
    }
}

return this
