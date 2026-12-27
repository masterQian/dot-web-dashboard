tasks.register<Zip>("demoZip") {
    from("examples/notes")
    archiveFileName.set("dot-notes-v1.destiny")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.register<Zip>("demoUpdateZip") {
    from("examples/notes")
    filesMatching("dot-app.json") {
        filter { line -> line.replace("\"version\": 1", "\"version\": 2") }
    }
    archiveFileName.set("dot-notes-v2.destiny")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.register<Zip>("checklistZip") {
    from("examples/checklist")
    archiveFileName.set("dot-checklist-v1.destiny")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.register<Zip>("exportCheckZip") {
    from("examples/export-check")
    archiveFileName.set("dot-export-check-v1.destiny")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
