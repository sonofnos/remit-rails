# Problems I hit

## Quotes came back empty

The first full test run failed 10 of 11. The quote entity has package-private fields and no getters, so the JSON response had nothing in it. Adding field visibility to the class fixed it.
