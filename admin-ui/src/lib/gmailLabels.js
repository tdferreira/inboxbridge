const GMAIL_LABEL_ID = /^Label_\w+$/i

/**
 * Gmail labels picked from a list are saved as their ID, such as `Label_12`.
 * These helpers translate between that saved value and the name people know.
 */
export function gmailLabelName(value, labels = []) {
  return labels.find((label) => label.id === value)?.name || value || ''
}

export function gmailLabelValue(text, labels = []) {
  return labels.find((label) => label.name === text)?.id || text
}

export function sourceTitle(sourceId, customLabel, labels = []) {
  const name = gmailLabelName(customLabel, labels)
  const unknownLabelId = name === customLabel && GMAIL_LABEL_ID.test(name)
  return name && !unknownLabelId ? name : sourceId
}

export function parseFolderLabelMappings(value) {
  if (!value || !value.trim()) {
    return []
  }
  return value
    .split(/[;\n\r]+/)
    .map((entry) => entry.trim())
    .filter(Boolean)
    .map((entry) => {
      const separator = entry.indexOf('=')
      if (separator <= 0 || separator === entry.length - 1) {
        return null
      }
      const folder = entry.slice(0, separator).trim()
      const label = entry.slice(separator + 1).trim()
      return folder && label ? { folder, label } : null
    })
    .filter(Boolean)
}

export function serializeFolderLabelMappings(mappings) {
  return mappings.map((mapping) => `${mapping.folder}=${mapping.label}`).join('\n')
}

export function describeFolderLabelMappings(value, labels = []) {
  return serializeFolderLabelMappings(
    parseFolderLabelMappings(value).map(({ folder, label }) => ({ folder, label: gmailLabelName(label, labels) }))
  )
}

export function usesPickedGmailLabel({ customLabel, folderLabelMappings }) {
  return GMAIL_LABEL_ID.test(customLabel || '')
    || parseFolderLabelMappings(folderLabelMappings).some(({ label }) => GMAIL_LABEL_ID.test(label))
}
