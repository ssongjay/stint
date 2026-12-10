#import <AppKit/AppKit.h>
#import <Foundation/Foundation.h>
#import <jni.h>

static const NSUInteger StintMaximumIssues = 12;
static const NSUInteger StintMaximumSuggestions = 5;

static NSArray<NSDictionary *> *StintCheckKoreanSpelling(NSString *text) {
    if (text.length == 0) return @[];

    NSSpellChecker *checker = NSSpellChecker.sharedSpellChecker;
    if (![checker.availableLanguages containsObject:@"ko"]) return @[];

    NSMutableArray<NSDictionary *> *issues = [NSMutableArray array];
    NSUInteger cursor = 0;
    NSInteger documentTag = [NSSpellChecker uniqueSpellDocumentTag];
    @try {
        while (cursor < text.length && issues.count < StintMaximumIssues) {
            NSRange range = [checker
                checkSpellingOfString:text
                startingAt:(NSInteger)cursor
                language:@"ko"
                wrap:NO
                inSpellDocumentWithTag:documentTag
                wordCount:NULL
            ];
            if (range.location == NSNotFound || range.length == 0) break;
            if (NSMaxRange(range) > text.length) break;

            NSArray<NSString *> *candidates = [checker
                guessesForWordRange:range
                inString:text
                language:@"ko"
                inSpellDocumentWithTag:documentTag
            ] ?: @[];
            NSMutableArray<NSString *> *suggestions = [NSMutableArray array];
            for (NSString *candidate in candidates) {
                if (![candidate isKindOfClass:NSString.class] || candidate.length == 0) continue;
                if (![suggestions containsObject:candidate]) [suggestions addObject:candidate];
                if (suggestions.count == StintMaximumSuggestions) break;
            }
            [issues addObject:@{
                @"start": @(range.location),
                @"endExclusive": @(NSMaxRange(range)),
                @"suggestions": suggestions,
            }];
            cursor = NSMaxRange(range);
        }
    } @finally {
        [checker closeSpellDocumentWithTag:documentTag];
    }
    return issues;
}

static jstring StintNewJavaString(JNIEnv *env, NSString *value) {
    NSUInteger length = value.length;
    unichar *characters = calloc(length, sizeof(unichar));
    if (length > 0) [value getCharacters:characters range:NSMakeRange(0, length)];
    jstring result = (*env)->NewString(env, (const jchar *)characters, (jsize)length);
    free(characters);
    return result;
}

JNIEXPORT jstring JNICALL
Java_dev_stint_app_ui_NativeKoreanSpellChecker_nativeCheck(
    JNIEnv *env,
    jobject self,
    jstring value
) {
    @autoreleasepool {
        if (value == NULL) return NULL;
        jsize length = (*env)->GetStringLength(env, value);
        const jchar *characters = (*env)->GetStringChars(env, value, NULL);
        if (characters == NULL) return NULL;
        NSString *text = [[NSString alloc]
            initWithCharacters:(const unichar *)characters length:(NSUInteger)length];
        (*env)->ReleaseStringChars(env, value, characters);

        __block NSArray<NSDictionary *> *issues = nil;
        void (^operation)(void) = ^{
            @try {
                issues = StintCheckKoreanSpelling(text);
            } @catch (NSException *error) {
                issues = @[];
            }
        };
        if (NSThread.isMainThread) {
            operation();
        } else {
            dispatch_sync(dispatch_get_main_queue(), operation);
        }
        NSData *data = [NSJSONSerialization dataWithJSONObject:(issues ?: @[]) options:0 error:nil];
        NSString *json = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding] ?: @"[]";
        return StintNewJavaString(env, json);
    }
}
