# Course analysis of a QA delivery

The [private course project](https://sonaruceqa.me/project/information?id=qa2627-andrade-uio-market-intelligence) uses the QA2627 naming convention. The older project retains its historical 1.0 analysis separately. The first analysis of the new project establishes its own baseline.

## One-time setup

1. Verify the target key `qa2627-andrade-uio-market-intelligence` in Project information. Keep the earlier `UIO-Market-Intelligence` project unchanged. Never reuse its dashboard measures as evidence for this project.
2. Check that the project branch in SonarQube is exactly `qa`, the new-code definition is **Previous version**, and the assigned gate is **QA-26-27-Gate**. Community Build uses a single branch. Do not pass a branch override. The scanner sets the display name to **QA2627 - Andrade - UIO Market Intelligence**.
3. Under **Project information → Tags**, add stable labels such as `qa2627`, `uio-market-intelligence` and `monorepo`. Preserve existing tags. Do not add a tag in SonarQube for every commit or release.
4. Protect Git tags matching `qa-v*` against unauthorized creation, updates and deletion. Create the GitHub environment `sonarqube-qa` with approval by a trusted reviewer and access restricted to those tags. Keep the analysis token in the environment secret `SONAR_TOKEN` only. Use the least privilege allowed by the course. Never put a token in a file, command line, pull request, log or artifact.
5. Set environment variables `SONAR_QA_PROJECT_KEY` to the confirmed project key and `SONAR_HOST_URL` to the approved HTTPS course origin. The workflow checks both before the scan. Review the allowlist if the course moves servers. This environment requires no AWS access.

## One version per delivery

A maintainer verifies the complete candidate on the GitHub QA branch, checks its CI, and creates one annotated Git tag on that exact commit once the delivery is authorized. Example for new functionality after 1.0: `qa-v1.1.0` maps to `sonar.projectVersion=1.1.0`. Increment patch for compatible fixes, minor for compatible functionality and major for breaking changes. Keep the tag and version unchanged for a retry. Never move tags. The Git SHA identifies the revision separately. Production release references have their own lifecycle.

On a policy PR the job tests the version checks and builds coverage without a course token. Only a push of a matching tag can request a course analysis. Before approval, check that the tag, QA SHA, successful QA CI and environment all belong to the intended delivery. The workflow checks the annotation, numeric version order and current QA commit again after approval. It never creates releases, tags or deployments.

The scan uses service bytecode and JaCoCo XML, Android debug bytecode, web LCOV and Python XML from the same checkout. It does not infer native client test coverage from the web suite. Test scope may differ from the service-specific PR jobs. Uploading coverage successfully and passing the course gate are separate results. A failed gate or timeout fails the scan step. Check the private dashboard before retrying. Only the authorized course reviewers can accept issues and review hotspots.

References: [changing the key](https://docs.sonarsource.com/sonarqube-community-build/project-administration/maintaining-project/changing-project-key), [project tags](https://docs.sonarsource.com/sonarqube-community-build/project-administration/setting-up-features/managing-project-tags), [analysis parameters](https://docs.sonarsource.com/sonarqube-community-build/analyzing-source-code/analysis-parameters/parameters-not-settable-in-ui).
