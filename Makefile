SHELL := /usr/bin/env bash
.DEFAULT_GOAL := help

ROOT := $(CURDIR)
CGO_ENABLED := 0
GO_ENV := CGO_ENABLED=$(CGO_ENABLED)
ANDROID_HOME ?= $(HOME)/Library/Android/sdk
SDK_VERSION ?= 0.1.0

.PHONY: help gate test-all test-go test-node test-python test-android \
	build-sample publish-android-local publish-android-github publish-android-static publish-android-pages clean

help: ## Show available Makefile targets
	@echo "mypush-sdk Makefile (Android Zero-GMS SDK + Go / Node.js / Python Server SDKs)"
	@awk 'BEGIN {FS = ":.*?## "} /^[a-zA-Z0-9_-]+:.*?## / { printf "  \033[36m%-24s\033[0m %s\n", $$1, $$2 }' $(MAKEFILE_LIST)

gate: test-go test-node test-python ## Run fast Go / Node.js / Python SDK tests

test-all: gate test-android ## Run all SDK tests including Android unit tests and release AAR

test-go: ## Test zero-dependency Go server SDK
	@cd "$(ROOT)/go" && $(GO_ENV) go test -count=1 ./...

test-node: ## Test zero-dependency Node.js / TypeScript server SDK
	@cd "$(ROOT)/node" && node --test test/client.test.mjs

test-python: ## Test zero-dependency Python server SDK
	@cd "$(ROOT)/python" && PYTHONPATH=. python3 -m unittest discover -s tests -v

test-android: ## Run Android SDK unit tests and assemble release AAR
	@cd "$(ROOT)/android" && ANDROID_HOME="$(ANDROID_HOME)" ./gradlew :mypush-sdk:testDebugUnitTest :mypush-sdk:assembleRelease -PmypushVersion="$(SDK_VERSION)" --no-configuration-cache

build-sample: ## Build standalone Android Demo App debug APK for real-device testing
	@cd "$(ROOT)/android" && ANDROID_HOME="$(ANDROID_HOME)" ./gradlew :sample-app:assembleDebug -PmypushVersion="$(SDK_VERSION)" --no-configuration-cache

publish-android-local: ## Publish com.xiaoxi.mypush:mypush-sdk to ~/.m2 Maven Local
	@cd "$(ROOT)/android" && ANDROID_HOME="$(ANDROID_HOME)" ./gradlew :mypush-sdk:publishToMavenLocal -PmypushVersion="$(SDK_VERSION)" --no-configuration-cache

publish-android-github: ## Publish Android SDK to GitHub Packages (requires GITHUB_ACTOR & GITHUB_TOKEN or gradle.properties gpr.user/gpr.key)
	@cd "$(ROOT)/android" && ANDROID_HOME="$(ANDROID_HOME)" ./gradlew :mypush-sdk:publishReleasePublicationToGitHubPackagesRepository -PmypushVersion="$(SDK_VERSION)" --no-configuration-cache

publish-android-static: ## Export static Maven repository into android/mypush-sdk/build/maven-repo
	@cd "$(ROOT)/android" && ANDROID_HOME="$(ANDROID_HOME)" ./gradlew :mypush-sdk:publishReleasePublicationToStaticRepoRepository -PmypushVersion="$(SDK_VERSION)" --no-configuration-cache

publish-android-pages: ## Build and push Android Maven repository to GitHub Pages (gh-pages branch, zero-token online install)
	@SDK_VERSION="$(SDK_VERSION)" ANDROID_HOME="$(ANDROID_HOME)" bash "$(ROOT)/scripts/publish-android-pages.sh"

clean: ## Remove local build artifacts across all SDKs
	@rm -rf "$(ROOT)/android/build" "$(ROOT)/android/mypush-sdk/build" "$(ROOT)/android/sample-app/build" "$(ROOT)/android/.kotlin"
	@find "$(ROOT)/python" -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true
