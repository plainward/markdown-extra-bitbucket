sh '''
    curl -s -u "$ADMIN_USR:$ADMIN_PSW" "$TARGET_URL/rest/plugins/1.0/?token=$UPM_TOKEN"
    cp "target/$ARTIFACT_ID-$PROJECT_VERSION.jar" "$REPO_NAME/$GIT_REPO_NAME/$PROJECT_VERSION/"
'''
