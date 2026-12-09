/* groovylint-disable CatchException, DuplicateMapLiteral, DuplicateStringLiteral, ImplicitReturnStatement, LineLength, NestedBlockDepth, ParameterCount */

def actualBranch = (env.CHANGE_BRANCH ?: (env.BRANCH_NAME ?: 'main'))

pipeline {
    agent none

    options {
        quietPeriod(60)
        disableConcurrentBuilds()
        timeout(time: 5, unit: 'MINUTES')
        skipDefaultCheckout()
    }

    environment {
        GIT_REPO = 'https://github.com/IsaacStarnes/NodeTestRepo'
        NPM_CONFIG_CACHE = "${WORKSPACE}/.npm"
    }

    stages {
        stage('Build and Test') {
            agent {
                docker {
                    image 'mcr.microsoft.com/playwright:v1.63.0-noble'
                }
            }

            stages {
                stage('Checkout Repo') {
                    steps {
                        script {
                            gitCheckout(repo: env.GIT_REPO, branch: actualBranch, skipTriggerCheck: true)
                        }
                    }
                }

                stage('Install Dependencies') {
                    steps {
                        dir('src/minimal-node-app') {
                            sh 'npm ci'
                            //sh 'npx playwright install --with-deps'
                        }
                    }
                }

                stage('Run Tests') {
                    steps {
                        dir('src/minimal-node-app') {
                            sh 'npm run test:all'

                            sh '''
                                echo "===== TEST RESULTS ====="
                                find test-results -type f | sort
                            '''

                            stash name: 'test-results', includes: "test-results/**/*", allowEmpty: true

                            publishHTML([
                                reportDir: 'test-results/playwright/report',
                                reportFiles: 'index.html',
                                reportName: 'Playwright Report',
                                allowMissing: true,
                                keepAll: true,
                                alwaysLinkToLastBuild: true,
                                useWrapperFileDirectly: true
                            ])
                        }
                    }
                }
            }
        }
    }
    post {
        always {
            node('linux_fleet') {
                script {
                    dir('unstash') {
                        echo 'Before unstash'
                        unstash 'test-results'
                        echo 'After unstash'
                        def allureResults = []
                        allureResults << [
                            path: 'test-results'
                        ]
                        allure(includeProperties: false, results: allureResults)
                        def archiveFolder = 'test-results'
                        //junit testResults: 'test-results/**/*.xml', allowEmptyResults: true
                        def results = junit(
                            testResults: "${archiveFolder}/**/*.xml",
                            testDataPublishers: [[$class: 'AttachmentPublisher']],
                            allowEmptyResults: true,
                            skipPublishingChecks: false)
                        //stashTestResults(results, suiteName, 1, archiveFolder)
                        //reportTestResultsForSuite(suiteName, 1)
                    }

                    publishHTML([
                        reportDir: 'src/minimal-node-app/test-results/playwright/report',
                        reportFiles: 'index.html',
                        reportName: 'Playwright Report',
                        allowMissing: true,
                        keepAll: true,
                        alwaysLinkToLastBuild: true,
                        useWrapperFileDirectly: true
                    ])

                    publishHTML([
                        reportDir: 'src/test-html',
                        reportFiles: 'test-html.html',
                        reportName: 'LEADTOOLS Website',
                        allowMissing: true,
                        keepAll: true,
                        alwaysLinkToLastBuild: true,
                        useWrapperFileDirectly: true
                    ])

                    def suite = 'Playwright Tests'

                    publishChecks(
                        name: 'ci/jenkins: ' + suite,

                        title: env.CHANGE_ID ? "[PR #${env.CHANGE_ID}] ${suite}" : suite,

                        summary: """
                        Summary goes here.
                        """.stripIndent(),

                        text: checkText ? "## First Failure\n\n${checkText}" : "All tests passed.",

                        status: 'COMPLETED',

                        conclusion: (failCount > 0 || incompleteResults)
                            ? 'FAILURE'
                            : 'SUCCESS',
                    )
                }
            }
        }
    }
}

def reportTestResultsForSuite(String suite, int maxShards) {
    dir('junitResults') {
        try {
            def missingShards = []

            def totalCount = 0
            def passCount = 0
            def failCount = 0
            def skipCount = 0
            def checkText = ''

            for (int shardNumber = 1; shardNumber <= maxShards; shardNumber++) {
                def wsName = suite.replace(' ', '')
                def resultsStash = "${wsName}-${shardNumber}-results"
                dir(resultsStash) {
                    try {
                        unstash resultsStash
                        def resultsFile = "${resultsStash}.json"
                        def results = readJSON(file: resultsFile)
                        totalCount += results.totalCount.toInteger()
                        passCount += results.passCount.toInteger()
                        failCount += results.failCount.toInteger()
                        skipCount += results.skipCount.toInteger()
                        if(results.failCount.toInteger() > 0 && checkText.isEmpty()) {
                            checkText =
                            """Shard ${results.failShard}
                            Test:
                            ${results.firstFailure}
                            Error:
                            ${results.failMessage}
                            """.stripIndent()
                        }
                    } catch (e) {
                        echo "Failed processing ${resultsStash} for suite ${suite}: ${e}"
                        missingShards << shardNumber
                    }
                }
            }

            def incompleteResults = !missingShards.isEmpty()
            if (incompleteResults) {
                checkText =
                    (checkText ? checkText + "\n\n" : "") +
                    """
                    Results could not be collected from shard(s): ${missingShards.join(', ')}
                    A shard terminated before publishing results.
                    """.stripIndent()
            }

            publishChecks( name: 'ci/jenkins: ' + suite,
                title: env.CHANGE_ID
                    ? "[PR #${env.CHANGE_ID}] ${suite}"
                    : suite,

                summary: """
                    Passed: ${passCount}
                    Failed: ${failCount}
                    Skipped: ${skipCount}
                    Total: ${totalCount}
                """.stripIndent(),

                text: checkText ? "## First Failure\n\n${checkText}" : "All tests passed.",

                status: 'COMPLETED',

                conclusion: (failCount > 0 || incompleteResults)
                    ? 'FAILURE'
                    : 'SUCCESS',
            )
        } finally {
            deleteDir()
        }
    }
}

def stashTestResults(def results, String suiteName, int shardNumber, String archiveFolder) {
    try {
        unstash 'tests-executed-marker'
    } catch (ignored) {
        writeFile file: 'tests-executed.marker', text: 'true'
        stash(
            name: 'tests-executed-marker',
            includes: 'tests-executed.marker'
        )
    }

    def normalizedSuiteName = suiteName.replace(' ', '')
    def resultsStash = "${normalizedSuiteName}-${shardNumber}-results"
    def resultsFile = "${resultsStash}.json"

    if(results.failCount > 0) {
        def firstFailure = ''
        def failMessage = ''
        def xmlFiles = findFiles(glob: "${archiveFolder}/**/*.xml")
        if (xmlFiles.length > 0) {
            def xml = readFile(file: xmlFiles[0].path)

            def match = (xml =~ /(?s)<testcase\b[^>]*name="([^"]+)"[^>]*>.*?<failure\b[^>]*message="([^"]+)"[^>]*>(.*?)<\/failure>/)
            if (match.find()) {
                firstFailure = match.group(1)
                def failureBody = match.group(3)
                def errorMatch = (failureBody =~ /Error:\s*([^\r\n]+)/)
                if (errorMatch.find()) {
                    failMessage = errorMatch.group(1).trim()
                } else {
                    failMessage = match.group(2)
                }
            } else {
                failMessage = 'A failed test was reported, but its failure details could not be parsed from the JUnit XML'
            }
        }
        else {
            failMessage = 'JUnit XML report was not found'
        }

        writeJSON(
            file: resultsFile,
            json: [
                passCount : results.passCount,
                failCount : results.failCount,
                skipCount : results.skipCount,
                totalCount: results.totalCount,
                firstFailure: firstFailure,
                failMessage : failMessage,
                failShard: shardNumber,
            ]
        )
    }
    else {
        writeJSON(
            file: resultsFile,
            json: [
                passCount : results.passCount,
                failCount : results.failCount,
                skipCount : results.skipCount,
                totalCount: results.totalCount
            ]
        )
    }
    echo "Stashing result file ${pwd()}/${resultsFile}"
    stash name: resultsStash, includes: resultsFile
}
