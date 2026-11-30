// Refreshes need confirmation before the tag job can advance its CVE baseline.
def publish(String filter, boolean waitForResult = false) {
    def job = 'mbabij-test-mysql-repo-sheet'
    try {
        def run = build job: job, wait: waitForResult, propagate: false, quietPeriod: 60, parameters: [
            string(name: 'SOURCE_JOB', value: env.JOB_NAME),
            string(name: 'SOURCE_BUILD', value: env.BUILD_NUMBER),
            string(name: 'CSV_FILTER', value: filter),
        ]
        return !waitForResult || run?.result == 'SUCCESS'
    } catch (InterruptedException err) {
        throw err
    } catch (Exception err) {
        echo "WARNING: did not start ${job}: ${err}"
        return false
    }
}

return this
