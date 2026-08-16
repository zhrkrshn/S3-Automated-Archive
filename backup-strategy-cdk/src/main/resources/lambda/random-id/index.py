import string
import random


def handler(event, context):
    """
    Custom resource onEvent handler used by the CDK `Provider` framework.

    The framework takes care of signaling SUCCESS/FAILED back to
    CloudFormation, so this handler only needs to return the desired
    resource data. On Delete there is nothing to clean up, since this
    resource does not manage any external state.
    """
    request_type = event["RequestType"]

    if request_type == "Delete":
        return {}

    props = event.get("ResourceProperties", {})
    length = int(props.get("Length", 8))
    random_id = "".join(
        random.choices(string.ascii_lowercase + string.digits, k=length)
    )

    return {"Data": {"RandomId": random_id}}
