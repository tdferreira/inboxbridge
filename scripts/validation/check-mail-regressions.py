"""Require executed regression cases in the current Maven verification reports."""
from pathlib import Path
import xml.etree.ElementTree as ET

REQUIRED = {
    'service.oauth.SystemOAuthAppSettingsServiceTest': ['placeholderClientIsNotPresentedAsConfigured'],
    'service.oauth.UserGmailConfigServiceTest': [
        'googleProfileFallsBackToSharedClientWhenUserSpecificSecretsMissing',
        'redirectAloneIsInsufficientAndPersonalClientsWorkBeforeFirstConsent',
    ],
    'service.user.UserMailDestinationConfigServiceTest': [
        'missingGoogleClientPreservesLinkedMicrosoftDestination',
        'viewForUserDoesNotReportGmailAsConnectedWhenOnlySharedClientExists',
    ],
    'web.oauth.GoogleOAuthResourceTest': ['startSelfExplainsMissingClientBeforeContactingGoogle'],
    'service.admin.AppUserServiceTest': ['deleteUserTellsOtherServicesThatTheMailboxesAreGone'],
    'service.oauth.OAuthCredentialServiceTest': [
        'retiringLegacySourceCredentialsPreservesDestinationsAndScopedKeys',
        'expiredGoogleSourceRefreshesOnlyItsOwnGrantAndReusesTheNewAccessToken',
    ],
    'service.mail.MailSourceConnectionServiceTest': [
        'runtimeGoogleOAuthRetriesOnceAndClearsCachedToken',
        'runtimeMicrosoftOAuthRetriesOnceAndInvalidatesCachedToken',
    ],
    'service.mail.ImapIdleWatchServiceGreenMailIntegrationTest': [
        'idleWatcherQueuesAndRunsAnIdleTriggeredPollWhenNewMailArrives',
        'idleWatcherQueuesAndRunsAnIdleTriggeredPollWhenMultipartMailWithAttachmentArrives',
        'reconnectQueuesCatchUpForMailDeliveredWhileTheServerWasDown',
        'renewalEndsAndReissuesIdleWithoutReopeningTheFolder',
    ],
    'service.oauth.SourceGrantTest': [
        'workersRequireCurrentOwnerBeforeReadingEitherProvidersCredentials',
        'scopesSurviveRenameButNotReuseOrEndpointChange',
        'oauthRequiresExactProviderHostProtocolPortAndTls',
    ],
    'service.user.UserEmailAccountServiceTest': [
        'previewsRejectForeignSystemAndReservedIdsBeforeConnecting',
        'deletedSourceCannotLendEitherProviderGrantToTheNextOwner',
        'reusedIdHasNoRunHistoryButKeepsDestinationCheckpoints',
        'renameKeepsGrantButStaleRuntimeCannotUseIt',
        'successfulOauthCompletionEnablesPendingOauthSource',
        'failedOauthValidationLeavesPendingOauthSourceDisabled',
    ],
    'web.PostgresAuthenticatedEndpointsQuarkusTest': [
        'missingGmailClientCannotReplaceAnExistingDestination',
        'unrelatedUserCannotPreviewOrRetryAnotherMailbox', 'encryptedGrantsAreOwnerBoundOnWorkersAndRemovedOnDeletion',
    ],
    'service.mail.MailSourceFetchServiceTest': ['oauthFetchAllowsSupportedProvidersAndRejectsOtherEndpoints'],
    'service.mail.MailSourceConnectionProbeServiceTest': [
        'oauthProbesAcceptProviderEndpointsAndRejectHostChanges', 'pop3ProbeOnlyReportsSampleMessageThatCouldBeDownloaded',
    ],
    'service.mail.MailSourceClientTest': [
        'reopenedFolderCannotSupplyAnUnidentifiedReplacement', 'toRawBytesFailsWhenFolderCannotBeReopened',
    ],
    'service.mail.MailSourceMessageMapperTest': [
        'withoutProtocolIdentityTheFallbackUsesContentEvenWithMessageId',
        'emptyDownloadIsRejectedEvenWhenServerConfirmsZeroBytes', 'droppedDownloadIsRepeatedForTheSameUid',
        'onlyTheFirstOfSeveralBadMessagesIsDownloadedTwice', 'messageRemovedDuringReconnectRemainsPending',
        'renumberedMailboxNeverDeliversAnotherMessage', 'messagesAfterLostConnectionAreMarkedWithoutTryingThem',
        'connectionClosedBetweenMessagesIsOpenedAgainOrReported', 'runFailsWhenNothingCouldBeDownloadedOrListed',
        'popMessageIsOnlyRepeatedWhenTheUidlStillMatches', 'messageOutsideAnyFolderIsReportedWithTheExceptionName',
        'exactReportedSizeStillRequiresConfirmation', 'messageWithAnotherSizeIsCompleteWhenServerHasNoMoreBytes',
        'messageIsUnreadableWhenServerHasMoreBytesOrDoesNotAnswer', 'stoppedPollNeverConnectsAgain',
        'rejectAmbiguousCompletionEvenAtReportedSize', 'changedGenerationCannotSelectReplacementForDeletion',
        'neverReidentifyBySequenceNumber', 'uidWithoutValidityIsNotTrusted',
        'popRetryFindsMovedUidlAndRejectsDuplicateIdentity', 'batchLimitDoesNotExposePartialBytes',
    ],
    'service.mail.MailSourceCheckpointSelectorTest': [
        'firstUidRemainsReachableWhenNewMailExceedsWindow',
        'imapCheckpointSelectionFiltersUnreadMessagesAfterCheckpointWhenRequested',
        'imapCheckpointSelectionFallsBackToTailWindowWhenUidValidityChanges',
    ],
    'service.mail.MailSourcePostPollActionServiceTest': [
        'moveWithoutSelectiveExpungePreservesSourceAndTarget', 'deleteWithoutSelectiveExpungePreservesSource',
    ],
    'service.mail.ImapIdleRefusedLoginTest': [
        'multipleFoldersAndPollsShareOneRefusalWindow', 'pauseDependsOnTheReason',
        'refusedPasswordIsTriedWithTheSameGrowingPausesAsNormalPolls', 'newPasswordIsTriedAtOnceDuringThePause',
        'acceptedLoginStartsWithShortPausesAgain', 'serverWithoutWorkingLoginSystemIsTriedAgainQuickly',
    ],
    'service.polling.SourceReadFailuresTest': [
        'fewFailuresKeepTheNormalInterval', 'completeOutageActivatesSourceCooldown', 'partialFailuresDoNotDelayNewMail',
        'foldersAreJudgedSeparatelyAndLostConnectionsAreNotCounted',
    ],
    'service.polling.SourcePollingStateServiceTest': [
        'firstUidCanBeAnchoredAtZero', 'retryDelayIsBoundedWithoutAbandonment',
    ],
    'service.destination.DestinationIdentityUpgradeServiceTest': [
        'upgradeBackfillsLegacyUserDestinationImportedMessagesAndCheckpoints',
        'upgradeDropsLegacyImportedMessageWhenModernSourceKeyDuplicateAlreadyExists',
        'upgradeDropsLegacyImportedMessageWhenModernRawShaDuplicateAlreadyExists',
    ],
    'service.polling.ImportDeduplicationServiceTest': [
        'reusedMessageIdDoesNotSuppressDifferentContent', 'changingOnlyAttachmentBytesRequiresAnotherImport',
        'exactReplayUsesItsOwnSanitizationStatusDespiteSharedHeader',
        'nativeKeyReplayWithChangedBytesCannotAuthorizeCleanup',
        'differentSourcesStillShareRawMimeDedupeWithinOneDestinationIdentity',
        'sameUserDifferentMailboxIdentityDoesNotShareDedupeState',
        'sanitizedImportKeepsOriginalMimeIdentityAndPreservesSourceOnDuplicateReplay',
    ],
    'service.polling.PollingSourceExecutionServiceTest': [
        'executeHoldsPopCheckpointBeforeUnreadableMessage', 'executeReportsLostConnectionAndHoldsOnlyUsableCheckpoints',
        'executeKeepsTransientDestinationFailureRetriable',
        'executeReportsServerFailureWithCooldownWhenAFolderDeliversNothing',
        'executeKeepsNormalIntervalWhenAFewMessagesFail',
    ],
    'service.polling.MailRecoveryQuarkusTest': [
        'greenMailRetriesFirstUidAcrossCommittedPagesWithoutReplayingDeliveredMail',
        'anotherPageWakesIdleEvenAfterSuccessfulDelivery',
        'reservationsSurviveIndependentTransactionsAndStayScoped', 'invalidBatchRollsBackWithoutAdvancingCursor',
    ],
    'service.polling.PostgresIdleSchedulerQuarkusTest': [
        'migratedDatabasePersistsAndIsolatesRecovery', 'reusedMessageIdSurvivesCommittedImportsAndPendingReplay',
    ],
    'service.polling.PollingServiceGreenMailIntegrationTest': [
        'idleNotificationDeliversNewAttachmentExactlyOnceAfterInitialCatchUp',
        'silentOpenWatchTimesOutReconnectsAndImportsMissedMailExactlyOnce',
        'imapReusedMessageIdImportsBothBodiesOnceAcrossPolls',
        'imapCleanupFollowsBothSuccessfulImportsWithReusedMessageId',
        'messageIdMatchAloneCannotDeleteDifferentContent',
        'pop3ReusedMessageIdImportsBothDistinctMessages',
        'imapReusedMessageIdImportsDifferentContentAcrossFolders',
        'imapMovedMessageIsRecognizedAsAlreadyImportedAfterFolderSwitch',
        'gmailInvalidAttachmentIsRetriedAsSanitizedCopyWhileOriginalStaysInGreenmail',
        'multiFolderImapPollingTracksIndependentPerFolderCheckpointsAndDedupeScopes',
        'messageThatFailsAfterHigherUidWasImportedIsRetriedOnNextPoll',
        'messageThatCouldNotBeReadIsRetriedOnNextPollWhenLaterMessagesSucceeded',
        'droppedConnectionDuringDownloadIsRetriedAndNoMessageIsLost',
        'messagesLeftAfterLostConnectionAreReportedAndImportedLater',
        'downloadRefusedHalfwayNeverImportsPartialMessageOrDeletesOriginal',
        'unreadableMessageRecoversAfterRepeatedFailuresAndNewMail',
        'outageOfAllDownloadsNeverSkipsWaitingMail', 'partialOutageDoesNotSkipAGroupOfWaitingMail',
        'refusedDownloadNeverImportsAnEmptyMessage',
        'partialMessageIsNotImportedWhenServerReportsTooSmallSize',
        'completeMessagesAreImportedWhenServerReportsWrongSizes',
        'schedulerRetriesFailedIdleImportWhileIdleConnectionIsHealthy', 'retriesPendingMailEvenWithSafetyPollingDisabled',
        'selectiveExpungeLeavesOtherClientsDeletionFlagsAlone', 'failedMoveDoesNotMarkOrDeleteOriginal',
        'pop3PollingUsesPersistedUidlCheckpointToResumeOnlyNewMail',
        'userScopedAndAllUsersPollingNeverMixMessagesAcrossUserDestinations',
        'pop3SourcesNeverMixMessagesAcrossDifferentUserDestinations',
    ],
}


def verify(directory, required=REQUIRED):
    for suite, cases in required.items():
        name = 'dev.inboxbridge.' + suite
        report = directory / ('TEST-' + name + '.xml')
        root = ET.parse(report).getroot()
        for case in cases:
            matches = [item for item in root.iter('testcase')
                       if item.get('classname') == name and item.get('name') == case]
            if len(matches) != 1 or any(child.tag in ('failure', 'error', 'skipped', 'flakyFailure', 'flakyError')
                                        for child in matches[0]):
                raise ValueError(f'Missing, duplicate, skipped or failing mail regression: {name}.{case}')


if __name__ == '__main__':
    verify(Path('target/surefire-reports'))
    print(f'Confirmed {sum(map(len, REQUIRED.values()))} mail regression cases.')
