# Android components are retained from the manifest, and kotlinx.serialization
# supplies consumer rules for generated serializers. Keep this file for
# app-specific reflection rules if new reflective entry points are added.

# libsu constructs the root-side component by name and its no-argument constructor.
-keep class org.srx.manager.data.AppInventoryService { public <init>(); }
