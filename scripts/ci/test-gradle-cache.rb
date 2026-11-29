require "open3"
require "yaml"

config = YAML.safe_load_file(File.expand_path("../../.circleci/config.yml", __dir__), aliases: true)
build, test, deploy = config.fetch("jobs").values_at("build", "test", "deploy")
images = [build, test, deploy].map { |job| job.fetch("docker").first.fetch("image") }
abort "Build, test, and deploy must use the same pinned Android image" unless
  images.uniq.size == 1 && images.first.match?(/\Acimg\/android:\d{4}\.\d{2}\.\d+\z/)

abort "Expected the APK build to use the large resource class" unless build.fetch("resource_class") == "large"

build_steps = build.fetch("steps")
assemble_step = build_steps.index do |step|
  step.is_a?(Hash) && step.dig("run", "command") == "./gradlew assembleDebug assembleDebugUnitTest"
end
abort "Expected the build job to assemble the debug APK and unit test outputs" unless assemble_step

saved_caches = build_steps.drop(assemble_step + 1).grep(Hash).filter_map { |step| step["save_cache"] }
saves_by_path = saved_caches.to_h { |cache| [cache.fetch("paths"), cache.fetch("key")] }

expected_keys = {
  ["build"] => "builds-{{ .Revision }}",
  ["app/build"] => "app-builds-{{ .Revision }}"
}
expected_keys.each do |paths, key|
  abort "Expected #{paths.join(', ')} to be saved with #{key}" unless saves_by_path[paths] == key
end

abort "Build and test must share a working directory" unless build.fetch("working_directory") == test.fetch("working_directory")

test_steps = test.fetch("steps")
abort "Expected the test job to restore caches after checkout and before running Gradle" unless
  test_steps.take(2) == ["checkout", "restore_gradle_cache"] &&
  test_steps.fetch(2).fetch("run").fetch("command") == "./gradlew jacoco"

restore_steps = config.fetch("commands").fetch("restore_gradle_cache").fetch("steps")
restored_keys = restore_steps.map { |step| step.fetch("restore_cache").fetch("key") }
dependency_key = saves_by_path.fetch(["~/.gradle"])
dependency_inputs = %w[gradle/wrapper/gradle-wrapper.properties settings.gradle build.gradle app/build.gradle app/gradle.lockfile]
repo_root = File.expand_path("../..", __dir__)
release_version_step = build_steps.fetch(1).fetch("run")
release_version_command = release_version_step.fetch("command")
version_name = File.read(File.join(repo_root, "app/build.gradle"))[/^\s*versionName\s+["']([^"']+)["']/, 1]
abort "Expected an app versionName" unless version_name

mismatched_tag = version_name == "0.0.0" ? "v1.0.0" : "v0.0.0"
{"" => true, "v#{version_name}" => true, mismatched_tag => false}.each do |tag, expected_success|
  output, status = Open3.capture2e({"CIRCLE_TAG" => tag}, "sh", "-ec", release_version_command, chdir: repo_root)
  abort "Unexpected release version check result for #{tag.inspect}: #{output}" unless
    status.success? == expected_success && (expected_success || output.include?("does not match versionName"))
end

cache_inputs = dependency_key.scan(/\{\{ checksum "([^"]+)" \}\}/).flatten
abort "Expected the Gradle dependency cache key to include each dependency input" unless
  cache_inputs == dependency_inputs && cache_inputs.all? { |path| File.file?(File.join(repo_root, path)) }

expected_restores = [dependency_key, *expected_keys.values]
abort "Expected each Gradle cache to be restored independently" unless restored_keys == expected_restores

workflow_jobs = config.fetch("workflows").fetch("test-and-deploy").fetch("jobs").reduce({}, :merge)
abort "Expected the test job to wait for the build job" unless workflow_jobs.fetch("test").fetch("requires") == ["build"]
approval = workflow_jobs.fetch("approve-play-release")
abort "Expected manual release approval after tests pass" unless
  approval.fetch("type") == "approval" && approval.fetch("requires") == ["test"]
abort "Expected the deploy job to wait for release approval" unless
  workflow_jobs.fetch("deploy").fetch("requires") == ["approve-play-release"]

release_filter = 'pipeline.git.tag matches /^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/'
abort "Expected release approval and deployment to run only for stable release tags" unless
  workflow_jobs.values_at("approve-play-release", "deploy").all? { |job| job.fetch("filters") == release_filter }
abort "Expected the build and test jobs to run for branches and release tags" unless
  workflow_jobs.values_at("build", "test").all? { |job| job.fetch("filters") == "pipeline.git.branch or (#{release_filter})" }

puts "CircleCI Gradle cache and release configuration passed"
