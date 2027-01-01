import { describe, expect, it } from 'vitest'
import { describeFolderLabelMappings, gmailLabelName, gmailLabelValue, sourceTitle, usesPickedGmailLabel } from './gmailLabels'

const labels = [
  { id: 'Label_161', name: 'Family/Mail', type: 'user' },
  { id: 'Label_7', name: 'Label_161', type: 'user' },
  { id: 'SPAM', name: 'Spam', type: 'system' }
]

describe('gmailLabels', () => {
  it('shows the name of a saved label ID and leaves other values alone', () => {
    expect(gmailLabelName('Label_161', labels)).toBe('Family/Mail')
    expect(gmailLabelName('Typed/Name', labels)).toBe('Typed/Name')
    expect(gmailLabelName('Label_999', labels)).toBe('Label_999')
    expect(gmailLabelName('', labels)).toBe('')
  })

  it('saves the ID of an existing label and the text of a new one', () => {
    expect(gmailLabelValue('Family/Mail', labels)).toBe('Label_161')
    expect(gmailLabelValue('Label_161', labels)).toBe('Label_7')
    expect(gmailLabelValue('Family/Ma', labels)).toBe('Family/Ma')
  })

  it('never uses an unknown label ID as the title of a source', () => {
    const source = { emailAccountId: 'family-mail', customLabel: 'Label_161' }
    expect(sourceTitle(source.emailAccountId, source.customLabel, labels)).toBe('Family/Mail')
    expect(sourceTitle(source.emailAccountId, source.customLabel)).toBe('family-mail')
    expect(sourceTitle('family-mail', 'Typed/Name')).toBe('Typed/Name')
    expect(sourceTitle('family-mail', '')).toBe('family-mail')
  })

  it('shows label names in folder mappings', () => {
    expect(describeFolderLabelMappings('INBOX=Label_161\nNews=Typed/News', labels)).toBe('INBOX=Family/Mail\nNews=Typed/News')
    expect(describeFolderLabelMappings('', labels)).toBe('')
    expect(describeFolderLabelMappings(null, labels)).toBe('')
  })

  it('recognizes sources that need label names', () => {
    expect(usesPickedGmailLabel({ customLabel: 'Label_161' })).toBe(true)
    expect(usesPickedGmailLabel({ customLabel: '', folderLabelMappings: 'INBOX=Label_161' })).toBe(true)
    expect(usesPickedGmailLabel({ customLabel: 'Typed/Name', folderLabelMappings: 'INBOX=Typed' })).toBe(false)
    expect(usesPickedGmailLabel({})).toBe(false)
  })
})
