require "yaml"

repo_root = File.expand_path("../..", __dir__)
dependabot = YAML.safe_load_file(File.join(repo_root, ".github/dependabot.yml"))
gradle = dependabot.fetch("updates").find { |update| update.fetch("package-ecosystem") == "gradle" }
ignores = gradle.fetch("ignore").to_h { |rule| rule.values_at("dependency-name", "versions") }

dependencies = {
  "kotlin-gradle-plugin" => "build.gradle",
  "kotlin-stdlib" => "app/build.gradle",
  "kotlin-reflect" => "app/build.gradle"
}
first_unsupported = Gem::Version.new("2.4.30")
versions = dependencies.map do |artifact, manifest|
  coordinate = "org.jetbrains.kotlin:#{artifact}"
  version = File.read(File.join(repo_root, manifest))[/#{Regexp.escape(coordinate)}:([^'"]+)/, 1]
  abort "Expected a CodeQL-compatible version of #{coordinate}" unless
    version && Gem::Version.new(version) < first_unsupported
  abort "Expected Dependabot to ignore unsupported versions of #{coordinate}" unless
    ignores.fetch(coordinate, []).include?("[#{first_unsupported},)")
  version
end

abort "Expected the Kotlin plugin and libraries to use the same version" unless versions.uniq.one?
puts "CodeQL Kotlin compatibility configuration passed"
