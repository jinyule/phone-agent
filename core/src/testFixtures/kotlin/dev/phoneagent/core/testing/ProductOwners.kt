package dev.phoneagent.core.testing

/**
 * The package the product's policy knows the app by on a phone running a build of this checkout
 * (`ProductConfig.ownPackages`, as the app's `productConfig` gives it). App tests pin
 * `productConfig` to it in the debug and the release variant, and pin to it what the two places
 * that assemble a task give the assembly. A rule over the app's sources counts the names that could
 * give a task other owners; it reads names, so it can be got round, and is a second line behind
 * review. A phone's log does not say it, so core's live import refuses a `live.json` that names
 * others, and a phone's build whose files these may come from (this one among them) are not this
 * checkout's: what it judged with may have been other names. That takes the phone's APK to be
 * built from a clean checkout of a commit those tests passed on.
 */
val PRODUCT_OWN_PACKAGES: Set<String> = setOf("dev.phoneagent")

/**
 * The labels the product's policy knows the app by on a phone (`ProductConfig.ownLabels`, as the
 * app's `productConfig` gives them): its name and its accessibility service's label, in every
 * language the app is translated to. Pinned and used as [PRODUCT_OWN_PACKAGES] is.
 */
val PRODUCT_OWN_LABELS: Set<String> = setOf("PhoneAgent", "PhoneAgent screen control", "PhoneAgent 屏幕控制")
