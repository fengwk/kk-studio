<job_result id="{{{id}}}" kind="{{{kind}}}" status="{{{status}}}">
<title>{{{title}}}</title>
{{#hasChildThread}}<thread_id>{{{childThreadId}}}</thread_id>
{{/hasChildThread}}{{#completed}}{{#hasReport}}<result>
{{{report}}}
</result>
{{/hasReport}}{{/completed}}{{^completed}}{{#hasReport}}<partial_result>
{{{report}}}
</partial_result>
{{/hasReport}}{{/completed}}{{#hasError}}<error>
{{{error}}}
</error>
{{/hasError}}{{#hasResume}}<resume>
{{{resume}}}
</resume>
{{/hasResume}}</job_result>
