# OpenNMS PagerDuty Plugin [![CircleCI](https://circleci.com/gh/OpenNMS-Plugins/opennms-pagerduty-plugin.svg?style=svg)](https://circleci.com/gh/OpenNMS-Plugins/opennms-pagerduty-plugin)


![arch](assets/pd-alerts.png "PagerDuty Integration")

## 🗺️ Overview

This plugin allows you to create PagerDuty incidents that correspond to alarms in OpenNMS by integrating with the [Events API v2](https://developer.pagerduty.com/docs/events-api-v2/overview/).

OpenNMS alarms map naturally to incidents in PagerDuty:
* Events create incidents
* Events are deduplicated by the `dedup_key` (or `reduction key` in OpenNMS)
* Incidents can be acknowledged while someone is working on the problem
* Incidents are cleared when there is no longer a problem

This plugin is compatible with OpenNMS Horizon 35 or higher (OpenNMS Integration API 2.x, Java 17).

## 📖 Documentation

The documentation is on [docs.opennms.com](https://docs.opennms.com/pagerduty/latest/).

## 🚀 Quick start

1. Copy the KAR file from the [latest release](https://github.com/OpenNMS-Plugins/opennms-pagerduty-plugin/releases/latest) to `$OPENNMS_HOME/deploy`.
2. In the Karaf shell, install the feature and add a PagerDuty service:
   ```shell
   feature:install opennms-plugins-pagerduty
   config:edit --alias core --factory org.opennms.plugins.pagerduty.services
   property-set routingKey "YOUR-INTEGRATION-KEY-HERE"
   property-set jexlFilter 'alarm.type == "PROBLEM"'
   config:update
   ```

A service without a `jexlFilter` forwards no alarms.

## 👩‍🔬 Developing

Build and install the plugin into your local Maven repository using:
```shell
make
```
> [!TIP]
> OpenNMS normally runs as root, so make sure the artifacts are installed in `/root/.m2` or try making `/root/.m2` symlink to your user's repository.
> The kar file is created in the `assembly/kar/target` directory.

From the OpenNMS Karaf shell:
```shell
feature:repo-add mvn:org.opennms.plugins/pagerduty-karaf-features/<MAVEN-POM-VERSION>/xml
feature:install opennms-plugins-pagerduty
```
> [!NOTE]
> Replace <MAVEN-POM-VERSION> with the version number from the pom.xml in your current working branch.

Update automatically:
```shell
bundle:watch *
```

Build the documentation in the directory `public`:
```shell
make docs
```
